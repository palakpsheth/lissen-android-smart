#!/usr/bin/env python3
"""Deterministic local mock Audiobookshelf server for Lissen Smart KVM emulator UI/E2E tests.

Pure Python 3 standard library; serves three multi-chapter audiobooks backed by
a generated 300-second 24 kHz 16-bit mono RIFF/WAVE stream (with HTTP Range
support) and valid PNG cover art so ExoPlayer buffers, plays, seeks, syncs,
and bookmarks 100% offline with zero external network dependency. book-3's
chapter marks leave a 40 s gap, the shape that used to desync the player.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import math
import os
import re
import secrets
import signal
import struct
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib
from collections import deque
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_RECORDED_REQUESTS = 2000
SAMPLE_RATE = 24_000
AUDIO_DURATION_SEC = 300
AUDIO_NUM_SAMPLES = SAMPLE_RATE * AUDIO_DURATION_SEC


def build_wav_bytes(duration_sec: int = AUDIO_DURATION_SEC) -> bytes:
    """Generate a gentle 24 kHz 16-bit mono PCM WAV (220 Hz low-amplitude tone)."""
    num_samples = SAMPLE_RATE * duration_sec
    data_size = num_samples * 2
    header = struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        36 + data_size,
        b"WAVE",
        b"fmt ",
        16,
        1,  # PCM
        1,  # mono
        SAMPLE_RATE,
        SAMPLE_RATE * 2,
        2,
        16,
        b"data",
        data_size,
    )
    # 1-second periodic chunk repeated duration_sec times so generation takes <5 ms
    one_sec = bytearray(SAMPLE_RATE * 2)
    for i in range(SAMPLE_RATE):
        sample = int(1200 * math.sin(2.0 * math.pi * 220.0 * i / SAMPLE_RATE))
        struct.pack_into("<h", one_sec, i * 2, sample)
    return header + bytes(one_sec) * duration_sec


def build_cover_png(rgb: tuple[int, int, int]) -> bytes:
    """Build a valid 64x64 solid-color RGB PNG using stdlib zlib."""
    width, height = 64, 64
    r, g, b = rgb
    row = bytes([0] + [r, g, b] * width)
    raw = row * height

    def chunk(tag: bytes, payload: bytes) -> bytes:
        crc = zlib.crc32(tag + payload) & 0xFFFFFFFF
        return struct.pack(">I", len(payload)) + tag + payload + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", ihdr)
        + chunk(b"IDAT", zlib.compress(raw, level=6))
        + chunk(b"IEND", b"")
    )


WAV_BYTES = build_wav_bytes(AUDIO_DURATION_SEC)
HALF_WAV_BYTES = build_wav_bytes(AUDIO_DURATION_SEC // 2)
COVERS = {
    "book-1": build_cover_png((235, 118, 52)),
    "book-2": build_cover_png((56, 114, 178)),
    "book-3": build_cover_png((120, 160, 90)),
    "book-4": build_cover_png((164, 92, 178)),
    "book-5": build_cover_png((80, 150, 150)),
    "book-6": build_cover_png((175, 68, 92)),
    "book-7": build_cover_png((66, 72, 134)),
    "book-8": build_cover_png((188, 146, 56)),
    "book-9": build_cover_png((112, 128, 144)),
    "book-10": build_cover_png((142, 68, 173)),
    "book-11": build_cover_png((41, 128, 185)),
    "book-12": build_cover_png((39, 174, 96)),
}
AUTHOR_COVERS = {
    "author-1": build_cover_png((92, 132, 196)),
    "author-5": build_cover_png((176, 108, 72)),
    "author-6": build_cover_png((72, 148, 116)),
    "author-9": build_cover_png((148, 88, 164)),
}

# Deliberately inconsistent server chapter metadata: unsorted, one inverted span, one
# overlap, one zero-length mark, a duplicate id, and a list ending before the audio.
# This mirrors what Audiobookshelf can return when embedded marks are stale or partial.
PATHOLOGICAL_CHAPTERS = [
    {"id": "p0", "start": 0.0, "end": 40.0, "title": "Opening"},
    {"id": "p1", "start": 90.0, "end": 60.0, "title": "Inverted"},
    {"id": "p2", "start": 30.0, "end": 90.0, "title": "Overlap"},
    {"id": "p3", "start": 90.0, "end": 90.0, "title": "Zero"},
    {"id": "p4", "start": 90.0, "end": 200.0, "title": "Middle"},
    {"id": "p4", "start": 200.0, "end": 290.0, "title": "Duplicate id"},
]


def chapters_for(
    b: dict, ino_overrides: dict[str, str] | None = None
) -> list[dict]:
    if b["id"] == "book-3":
        base = [dict(ch) for ch in PATHOLOGICAL_CHAPTERS]
    elif "chapters" in b:
        base = [dict(ch) for ch in b["chapters"]]
    else:
        base = [
            {"id": "0", "start": 0.0, "end": 150.0, "title": "1 - Evening Calm"},
            {
                "id": "1",
                "start": 150.0,
                "end": float(AUDIO_DURATION_SEC),
                "title": "2 - Deep Sleep",
            },
        ]
    if ino_overrides:
        for ch in base:
            cid = ch.get("id")
            if cid in ino_overrides:
                ch["id"] = ino_overrides[cid]
    return base


LIBRARY_ID = "lib-audiobooks-1"
USER_ID = f"user-{secrets.token_hex(4)}"
ACCESS_TOKEN = secrets.token_urlsafe(32)
REFRESH_TOKEN = secrets.token_urlsafe(32)

BOOKS = [
    {
        "id": "book-1",
        "ino": "1001",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700000000000,
        "updatedAt": 1700000000000,
        "ctimeMs": 1700000000000,
        "title": "A Sleepy Hollow Journey",
        "subtitle": "Smart Timer Verification Edition",
        "authorId": "author-1",
        "authorName": "Washington Irving",
        "authorNameLF": "Irving, Washington",
        "narrator": "Local Narrator",
        "genre": "Classic",
        "genres": ["Classic"],
        "seriesId": "series-1",
        "seriesName": "Midnight Tales",
        "seriesSeq": "1",
        "series": [{"id": "series-1", "name": "Midnight Tales", "sequence": "1"}],
        "description": "Deterministic five-chapter audiobook for Lissen Smart KVM UI/E2E verification.",
        "publisher": "Lissen Smart Test Press",
        "publishedYear": "2026",
        "duration": float(AUDIO_DURATION_SEC),
        "fileIno": "file-book-1-main",
        "filename": "sleepy_hollow.wav",
        "chapters": [
            {"id": "0", "start": 0.0, "end": 150.0, "title": "1 - Evening Calm"},
            {"id": "1", "start": 150.0, "end": 220.0, "title": "2 - Deep Sleep"},
            {"id": "2", "start": 220.0, "end": 250.0, "title": "3 - Quiet Hours"},
            {"id": "3", "start": 250.0, "end": 275.0, "title": "4 - Midnight Drift"},
            {
                "id": "4",
                "start": 275.0,
                "end": float(AUDIO_DURATION_SEC),
                "title": "5 - Morning Light",
            },
        ],
    },
    {
        "id": "book-2",
        "ino": "1002",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700000100000,
        "updatedAt": 1700000100000,
        "ctimeMs": 1700000100000,
        "title": "Zephyr Night Stories",
        "subtitle": "Second Verification Volume",
        "authorId": "author-2",
        "authorName": "Clara Vance",
        "authorNameLF": "Vance, Clara",
        "narrator": "Local Narrator",
        "genre": "Fiction",
        "genres": ["Fiction"],
        "seriesId": "series-1",
        "seriesName": "Midnight Tales",
        "seriesSeq": "2",
        "series": [{"id": "series-1", "name": "Midnight Tales", "sequence": "2"}],
        "description": "Second deterministic test audiobook for E2E library and progress checks.",
        "publisher": "Lissen Smart Test Press",
        "publishedYear": "2026",
        "duration": float(AUDIO_DURATION_SEC),
        "fileIno": "file-book-2-main",
        "filename": "zephyr_nights.wav",
        "chapters": [
            {"id": "0", "start": 0.0, "end": 150.0, "title": "1 - Evening Calm"},
            {
                "id": "1",
                "start": 150.0,
                "end": float(AUDIO_DURATION_SEC),
                "title": "2 - Deep Sleep",
            },
        ],
    },
    {
        # Gapped timeline fixture: 40 s between chapter 1 and 2, last mark at the audio end.
        # The oldest addedAt keeps it behind book-1 wherever the list is ordered by recency.
        "id": "book-4",
        "ino": "1004",
        "libraryId": LIBRARY_ID,
        "addedAt": 1699999900000,
        "updatedAt": 1699999900000,
        "ctimeMs": 1699999900000,
        "title": "Middle Night Gaps",
        "subtitle": "Gapped Chapters Edition",
        "authorId": "author-3",
        "authorName": "Ada Marsh",
        "authorNameLF": "Marsh, Ada",
        "narrator": "Local Narrator",
        "genre": "Fiction",
        "genres": ["Fiction"],
        "seriesId": "series-1",
        "seriesName": "Midnight Tales",
        "seriesSeq": "3",
        "series": [{"id": "series-1", "name": "Midnight Tales", "sequence": "3"}],
        "description": "Deterministic three-chapter audiobook whose marks leave a 40 s gap.",
        "publisher": "Lissen Smart Test Press",
        "publishedYear": "2026",
        "duration": float(AUDIO_DURATION_SEC),
        "fileIno": "file-book-4-main",
        "filename": "middle_night_gaps.wav",
        "chapters": [
            {"id": "0", "start": 0.0, "end": 90.0, "title": "1 - Drifting Off"},
            {"id": "1", "start": 130.0, "end": 220.0, "title": "2 - Quiet Gap"},
            {
                "id": "2",
                "start": 220.0,
                "end": float(AUDIO_DURATION_SEC),
                "title": "3 - Deep Drift",
            },
        ],
    },
    {
        "id": "book-3",
        "ino": "1003",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700000200000,
        "updatedAt": 1700000200000,
        "ctimeMs": 1700000200000,
        "title": "Zzz Pathological Chapters",
        "subtitle": "Inconsistent Chapter Metadata",
        "authorId": "author-11",
        "authorName": "Fixture Author",
        "authorNameLF": "Author, Fixture",
        "narrator": "Local Narrator",
        "genre": "Fiction",
        "genres": ["Fiction"],
        "seriesId": "series-2",
        "seriesName": "Midnight Tales II",
        "seriesSeq": "1",
        "series": [{"id": "series-2", "name": "Midnight Tales II", "sequence": "1"}],
        "description": "Deterministic audiobook with inconsistent chapter metadata.",
        "publisher": "Lissen Smart Test Press",
        "publishedYear": "2026",
        "duration": float(AUDIO_DURATION_SEC),
        "fileIno": "file-book-3-main",
        "filename": "pathological.wav",
    },
    {
        "id": "book-5",
        "ino": "1005",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700000300000,
        "updatedAt": 1700000300000,
        "ctimeMs": 1700000300000,
        "title": "Solo Drift Chronicles",
        "subtitle": "Standalone Verification Edition",
        "authorId": "author-4",
        "authorName": "Morgan Hale",
        "authorNameLF": "Hale, Morgan",
        "narrator": "Local Narrator",
        "genre": "Science Fiction",
        "genres": ["Science Fiction"],
        "seriesId": None,
        "seriesName": "",
        "seriesSeq": "",
        "series": [],
        "description": "Standalone deterministic audiobook with no series membership.",
        "publisher": "Lissen Smart Test Press",
        "publishedYear": "2026",
        "duration": float(AUDIO_DURATION_SEC),
        "fileIno": "file-book-5-main",
        "filename": "solo_drift.wav",
    },
    {
        # Real-data provenance: ABS 2.37.1 live collection (1,943 books, 265 series) has 3 series
        # containing ", " in the name, including "Fred, the Vampire Accountant".
        "id": "book-6",
        "ino": "1006",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700000400000,
        "updatedAt": 1700000400000,
        "ctimeMs": 1700000400000,
        "title": "The Utterly Uninteresting Tales of Fred",
        "subtitle": "Comma-in-Series-Name Fixture",
        "authorId": "author-5",
        "authorName": "Drew Hayes",
        "authorNameLF": "Hayes, Drew",
        "narrator": "Kirby Heyborne",
        "genre": "Urban Fantasy",
        "genres": ["Urban Fantasy"],
        "seriesId": "series-fred",
        "seriesName": "Fred, the Vampire Accountant",
        "seriesSeq": "01",
        "series": [
            {
                "id": "series-fred",
                "name": "Fred, the Vampire Accountant",
                "sequence": "01",
            }
        ],
        "description": "Real-provenance ABS 2.37.1 fixture with a comma inside the series name.",
        "publisher": "Tantor Audio",
        "publishedYear": "2015",
        "duration": float(AUDIO_DURATION_SEC),
        "fileIno": "file-book-6-main",
        "filename": "fred_vampire_01.wav",
    },
    {
        # Real-data provenance: ABS 2.37.1 live collection has 1 dual-series book ("Night Fall")
        # appearing in both "Secret Histories (Eddie Drood) #12" and "Nightside #13".
        "id": "book-7",
        "ino": "1007",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700000500000,
        "updatedAt": 1700000500000,
        "ctimeMs": 1700000500000,
        "title": "Night Fall",
        "subtitle": "Dual-Series Fixture",
        "authorId": "author-6",
        "authorName": "Simon R. Green",
        "authorNameLF": "Green, Simon R.",
        "narrator": "Gideon Emery",
        "genre": "Urban Fantasy",
        "genres": ["Urban Fantasy", "Mystery"],
        "seriesId": "series-eddie-drood",
        "seriesName": "Secret Histories (Eddie Drood)",
        "seriesSeq": "12",
        "series": [
            {
                "id": "series-eddie-drood",
                "name": "Secret Histories (Eddie Drood)",
                "sequence": "12",
            },
            {
                "id": "series-nightside",
                "name": "Nightside",
                "sequence": "13",
            },
        ],
        "description": "Real-provenance ABS 2.37.1 fixture belonging to two distinct series.",
        "publisher": "Recorded Books",
        "publishedYear": "2018",
        "duration": float(AUDIO_DURATION_SEC),
        "fileIno": "file-book-7-main",
        "filename": "night_fall.wav",
    },
    {
        "id": "book-8",
        "ino": "1008",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700000600000,
        "updatedAt": 1700000600000,
        "ctimeMs": 1700000600000,
        "title": "Multi-Part Resonance",
        "subtitle": "Two Audio Files Fixture",
        "authorId": "author-7",
        "authorName": "Nora Sterling",
        "authorNameLF": "Sterling, Nora",
        "narrator": "Local Narrator",
        "genre": "Fiction",
        "genres": ["Fiction"],
        "seriesId": None,
        "seriesName": "",
        "seriesSeq": "",
        "series": [],
        "description": "Deterministic standalone audiobook split across two WAV audio files.",
        "publisher": "Lissen Smart Test Press",
        "publishedYear": "2026",
        "duration": float(AUDIO_DURATION_SEC),
        "audioFiles": [
            {
                "index": 1,
                "ino": "file-book-8-part1",
                "duration": float(AUDIO_DURATION_SEC // 2),
                "filename": "multi_part_01.wav",
                "bytes": HALF_WAV_BYTES,
            },
            {
                "index": 2,
                "ino": "file-book-8-part2",
                "duration": float(AUDIO_DURATION_SEC // 2),
                "filename": "multi_part_02.wav",
                "bytes": HALF_WAV_BYTES,
            },
        ],
        "chapters": [
            {"id": "0", "start": 0.0, "end": 150.0, "title": "Part 1 - Signal"},
            {
                "id": "1",
                "start": 150.0,
                "end": float(AUDIO_DURATION_SEC),
                "title": "Part 2 - Echo",
            },
        ],
    },
    {
        # Real-data provenance: ABS 2.37.1 live collection has 291/1,943 books with 0 chapters
        # alongside valid audioFiles and positive duration.
        "id": "book-9",
        "ino": "1009",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700000700000,
        "updatedAt": 1700000700000,
        "ctimeMs": 1700000700000,
        "title": "Chapterless Nocturne",
        "subtitle": "Zero-Chapter Valid Audio Fixture",
        "authorId": "author-8",
        "authorName": "Elena Vance",
        "authorNameLF": "Vance, Elena",
        "narrator": "Local Narrator",
        "genre": "Fiction",
        "genres": ["Fiction"],
        "seriesId": None,
        "seriesName": "",
        "seriesSeq": "",
        "series": [],
        "description": "Real-provenance ABS 2.37.1 fixture with zero chapter markers and valid audioFiles.",
        "publisher": "Lissen Smart Test Press",
        "publishedYear": "2026",
        "duration": float(AUDIO_DURATION_SEC),
        "fileIno": "file-book-9-main",
        "filename": "chapterless_nocturne.wav",
        "chapters": [],
    },
    {
        # Real-data provenance: paired omnibus range '1-19' colliding at float 1.0 with '01'.
        # Listed BEFORE book-10 (1999) so GET /api/authors/author-9 returns [2003, 1999] in wire
        # order, genuinely exercising client-side Published year ASC (1999 -> 2003) sorting.
        "id": "book-11",
        "ino": "1011",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700000900000,
        "updatedAt": 1700000900000,
        "ctimeMs": 1700000900000,
        "title": "New Jedi Order Omnibus",
        "subtitle": "Float-Collision Range Sequence Fixture",
        "authorId": "author-9",
        "authorName": "R. A. Salvatore",
        "authorNameLF": "Salvatore, R. A.",
        "narrator": "Marc Thompson",
        "genre": "Science Fiction",
        "genres": ["Science Fiction"],
        "seriesId": "series-sw-njo",
        "seriesName": "Star Wars: The New Jedi Order",
        "seriesSeq": "1-19",
        "series": [
            {
                "id": "series-sw-njo",
                "name": "Star Wars: The New Jedi Order",
                "sequence": "1-19",
            }
        ],
        "description": "Real-provenance ABS 2.37.1 range sequence fixture colliding with '01' at float 1.0.",
        "publisher": "Random House Audio",
        "publishedYear": "2003",
        "duration": float(AUDIO_DURATION_SEC),
        "fileIno": "file-book-11-main",
        "filename": "njo_omnibus.wav",
    },
    {
        # Real-data provenance: ABS 2.37.1 live collection series "Star Wars: The New Jedi Order"
        # has a CAST(sequence AS FLOAT) collision between '01' and range '1-19' (plus ':' in name).
        "id": "book-10",
        "ino": "1010",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700000800000,
        "updatedAt": 1700000800000,
        "ctimeMs": 1700000800000,
        "title": "Vector Prime",
        "subtitle": "Float-Collision Single Sequence Fixture",
        "authorId": "author-9",
        "authorName": "R. A. Salvatore",
        "authorNameLF": "Salvatore, R. A.",
        "narrator": "Marc Thompson",
        "genre": "Science Fiction",
        "genres": ["Science Fiction"],
        "seriesId": "series-sw-njo",
        "seriesName": "Star Wars: The New Jedi Order",
        "seriesSeq": "01",
        "series": [
            {
                "id": "series-sw-njo",
                "name": "Star Wars: The New Jedi Order",
                "sequence": "01",
            }
        ],
        "description": "Real-provenance ABS 2.37.1 float-collision fixture ('01' vs '1-19').",
        "publisher": "Random House Audio",
        "publishedYear": "1999",
        "duration": float(AUDIO_DURATION_SEC),
        "fileIno": "file-book-10-main",
        "filename": "vector_prime.wav",
    },
    {
        # Real-data provenance: ABS 2.37.1 live collection non-ASCII series name ("Portal to Xibalbá").
        "id": "book-12",
        "ino": "1012",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700001000000,
        "updatedAt": 1700001000000,
        "ctimeMs": 1700001000000,
        "title": "Portal to Xibalbá",
        "subtitle": "Unicode Diacritic Series Fixture",
        "authorId": "author-10",
        "authorName": "J. E. Feldman",
        "authorNameLF": "Feldman, J. E.",
        "narrator": "Local Narrator",
        "genre": "Fantasy",
        "genres": ["Fantasy"],
        "seriesId": "series-xibalba",
        "seriesName": "Portal to Xibalbá",
        "seriesSeq": "1",
        "series": [
            {
                "id": "series-xibalba",
                "name": "Portal to Xibalbá",
                "sequence": "1",
            }
        ],
        "description": "Real-provenance ABS 2.37.1 Unicode diacritic series fixture.",
        "publisher": "Lissen Smart Test Press",
        "publishedYear": "2026",
        "duration": float(AUDIO_DURATION_SEC),
        "fileIno": "file-book-12-main",
        "filename": "portal_to_xibalba.wav",
    },
]
BOOKS_BY_ID = {b["id"]: b for b in BOOKS}
ACTIVE_CONTINUE_LISTENING_BOOK_IDS = ("book-1", "book-5")


def audio_files_for(
    b: dict, ino_overrides: dict[str, str] | None = None
) -> list[dict]:
    if b.get("audioFiles"):
        files = [dict(af) for af in b["audioFiles"]]
    else:
        files = [
            {
                "index": 1,
                "ino": b["fileIno"],
                "duration": float(b.get("duration", AUDIO_DURATION_SEC)),
                "filename": b["filename"],
                "bytes": WAV_BYTES,
            }
        ]
    if ino_overrides:
        for af in files:
            orig_ino = af["ino"]
            if orig_ino in ino_overrides:
                af["ino"] = ino_overrides[orig_ino]
    return files


def audio_bytes_for(
    item_id: str,
    file_ino: str,
    ino_overrides: dict[str, str] | None = None,
) -> bytes | None:
    book = BOOKS_BY_ID.get(item_id)
    if book is None:
        return None
    for af in audio_files_for(book, ino_overrides):
        if af["ino"] == file_ino:
            return af["bytes"]
    return None


def book_genres(b: dict) -> list[str]:
    if "genres" in b:
        return list(b["genres"])
    return [b["genre"]] if b.get("genre") else []


def book_narrators(b: dict) -> list[str]:
    if "narrators" in b:
        return list(b["narrators"])
    return [b["narrator"]] if b.get("narrator") else []


def media_size_for(b: dict) -> int:
    return sum(len(af["bytes"]) for af in audio_files_for(b))


def series_entries_for(b: dict) -> list[dict]:
    if "series" in b:
        return list(b["series"])
    if b.get("seriesName"):
        return [
            {
                "id": b.get("seriesId") or "",
                "name": b["seriesName"],
                "sequence": b.get("seriesSeq", ""),
            }
        ]
    return []


def format_series_name(b: dict) -> str:
    parts = []
    for entry in series_entries_for(b):
        name = entry.get("name") or ""
        if not name:
            continue
        seq = entry.get("sequence")
        parts.append(f"{name} #{seq}" if seq else name)
    return ", ".join(parts)


def sequence_sort_key(seq: str | None, fallback_title: str) -> tuple:
    raw = (seq or "").strip()
    if raw:
        m = re.match(r"^(-?\d+(?:\.\d+)?)", raw)
        if m:
            return (0, float(m.group(1)), raw, fallback_title.lower())
    return (1, float("inf"), raw, fallback_title.lower())


def ignore_prefix(name: str) -> str:
    lower = name.lower()
    for prefix in ("the ", "a ", "an "):
        if lower.startswith(prefix):
            return name[len(prefix) :]
    return name


def parse_published_year(raw: object) -> int | None:
    if raw is None:
        return None
    s = str(raw).strip()
    m = re.match(r"^(\d{1,4})(?:[^0-9A-Za-z].*)?$", s, re.DOTALL)
    if not m:
        return None
    year = int(m.group(1))
    return year if 1 <= year <= 9999 else None


def published_year_sort_key(raw_year: object, tie_breaker: str, desc: bool) -> tuple:
    year = parse_published_year(raw_year)
    if year is None:
        return (1, 0, tie_breaker)
    return (0, -year if desc else year, tie_breaker)


def weak_etag(raw: bytes) -> str:
    digest = hashlib.sha256(raw).hexdigest()[:16]
    return f'W/"{len(raw)}-{digest}"'


def etag_matches(if_none_match: str | None, etag: str) -> bool:
    if not if_none_match:
        return False
    target = etag[2:] if etag.startswith("W/") else etag
    for part in if_none_match.split(","):
        token = part.strip()
        if token == "*":
            return True
        candidate = token[2:] if token.startswith("W/") else token
        if candidate == target:
            return True
    return False


VALID_PROGRESS_FILTERS = frozenset(
    {"not-finished", "finished", "in-progress", "not-started"}
)


def _decode_prefixed_b64_filter(filter_value: str, prefix: str) -> str | None:
    if not filter_value.startswith(prefix):
        return None
    raw_b64 = filter_value[len(prefix) :].strip().replace(" ", "+")
    raw_b64 = raw_b64.replace("-", "+").replace("_", "/")
    padded = raw_b64 + "=" * (-len(raw_b64) % 4)
    try:
        return base64.b64decode(padded).decode("utf-8")
    except Exception:
        return None


def decode_series_filter(filter_value: str) -> str | None:
    return _decode_prefixed_b64_filter(filter_value, "series.")


def decode_genres_filter(filter_value: str) -> str | None:
    return _decode_prefixed_b64_filter(filter_value, "genres.")


def decode_narrators_filter(filter_value: str) -> str | None:
    return _decode_prefixed_b64_filter(filter_value, "narrators.")


def decode_progress_filter(filter_value: str) -> str | None:
    decoded = _decode_prefixed_b64_filter(filter_value, "progress.")
    if decoded is None:
        return None
    stripped = decoded.strip()
    return stripped if stripped in VALID_PROGRESS_FILTERS else None


def matches_progress_filter(
    book_id: str,
    progress_filter: str,
    progress_snapshot: dict[str, dict],
) -> bool:
    entry = progress_snapshot.get(book_id)
    if entry is None:
        return progress_filter in ("not-finished", "not-started")
    is_finished = bool(entry.get("isFinished", False))
    current_time = float(entry.get("currentTime", 0.0))
    if progress_filter == "finished":
        return is_finished
    if progress_filter == "not-finished":
        return not is_finished
    if progress_filter == "in-progress":
        return (not is_finished) and current_time > 0.0
    if progress_filter == "not-started":
        return (not is_finished) and current_time <= 0.0
    return True


class MockAbsState:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.progress: dict[str, dict] = {}
        self.bookmarks: list[dict] = []
        self.sessions: dict[str, str] = {}
        self.synced_local_sessions: dict[str, dict] = {}
        self._session_counter = 0
        self.download_config: dict = {}
        self.requests: deque[dict] = deque(maxlen=MAX_RECORDED_REQUESTS)
        self.ino_overrides: dict[str, dict[str, str]] = {}
        self.item_updated_at_overrides: dict[str, int] = {}
        self._ino_mutation_counter = 0
        self.reset()

    def _default_download_config(self) -> dict:
        return {
            "chunkDelayMs": 0,
            "chunkSize": 65536,
            "failItemIds": {},
            "failStatus": 500,
            "failRemaining": {},
            "failAfterBytes": None,
        }

    def reset(self) -> None:
        with self.lock:
            now_ms = int(time.time() * 1000)
            # Real-data provenance: ABS 2.37.1 returns 404 on GET /api/me/progress/{id} for untouched
            # books (no mediaProgress row); prime only active Continue Listening items so E2E stays green.
            self.progress = {
                book_id: {
                    "id": f"prog-{book_id}",
                    "libraryItemId": book_id,
                    "episodeId": None,
                    "duration": float(
                        BOOKS_BY_ID[book_id].get("duration", AUDIO_DURATION_SEC)
                    ),
                    "currentTime": 0.0,
                    "isFinished": False,
                    "hideFromContinueListening": False,
                    "lastUpdate": now_ms,
                    "startedAt": now_ms,
                    "finishedAt": None,
                    "progress": 0.0,
                }
                for book_id in ACTIVE_CONTINUE_LISTENING_BOOK_IDS
                if book_id in BOOKS_BY_ID
            }
            self.bookmarks = []
            self.sessions = {}
            self.synced_local_sessions = {}
            self._session_counter = 0
            self.download_config = self._default_download_config()
            self.requests.clear()
            self.ino_overrides = {}
            self.item_updated_at_overrides = {}
            self._ino_mutation_counter = 0

    def record_request(self, method: str, path: str, query: str) -> None:
        if path in ("/__requests", "/__reset_requests"):
            return
        entry = {
            "method": method,
            "path": path,
            "query": query,
            "timestamp": int(time.time() * 1000),
        }
        with self.lock:
            self.requests.append(entry)

    def get_requests(self) -> list[dict]:
        with self.lock:
            return [dict(r) for r in self.requests]

    def reset_requests(self) -> None:
        with self.lock:
            self.requests.clear()

    def get_ino_overrides(self, item_id: str) -> dict[str, str]:
        with self.lock:
            return dict(self.ino_overrides.get(item_id, {}))

    def get_item_updated_at(self, item_id: str, default_updated_at: int) -> int:
        with self.lock:
            return self.item_updated_at_overrides.get(item_id, default_updated_at)

    def get_item_updated_at_override(self, item_id: str) -> int | None:
        with self.lock:
            return self.item_updated_at_overrides.get(item_id)

    def mutate_ino(
        self, item_id: str, suffix: str | None = None
    ) -> dict[str, str] | None:
        book = BOOKS_BY_ID.get(item_id)
        if book is None:
            return None
        with self.lock:
            raw_suffix = str(suffix).strip() if suffix is not None else ""
            if raw_suffix:
                eff_suffix = raw_suffix
            else:
                self._ino_mutation_counter += 1
                eff_suffix = f"m{self._ino_mutation_counter}"
            sep = "" if eff_suffix.startswith(("-", "_", ".")) else "-"
            item_overrides = self.ino_overrides.setdefault(item_id, {})
            mapping: dict[str, str] = {}
            for af in audio_files_for(book):
                orig_ino = af["ino"]
                old_ino = item_overrides.get(orig_ino, orig_ino)
                candidate = f"{orig_ino}{sep}{eff_suffix}"
                new_ino = (
                    candidate if candidate != old_ino else f"{old_ino}{sep}{eff_suffix}"
                )
                item_overrides[orig_ino] = new_ino
                mapping[old_ino] = new_ino
            base_updated_at = int(book.get("updatedAt", book["addedAt"]))
            prev_updated_at = self.item_updated_at_overrides.get(
                item_id, base_updated_at
            )
            self.item_updated_at_overrides[item_id] = prev_updated_at + 1000
            return mapping

    def set_download_config(self, payload: dict) -> dict:
        with self.lock:
            cfg = self.download_config
            delay_val = payload.get("chunkDelayMs", payload.get("chunk_delay_ms"))
            if delay_val is not None:
                cfg["chunkDelayMs"] = max(0, int(delay_val))
            size_val = payload.get("chunkSize", payload.get("chunk_size"))
            if size_val is not None:
                cfg["chunkSize"] = max(1024, int(size_val))
            status_val = payload.get("failStatus", payload.get("fail_status"))
            if status_val is not None:
                cfg["failStatus"] = int(status_val)
            fail_after = payload.get("failAfterBytes", payload.get("fail_after_bytes"))
            if "failAfterBytes" in payload or "fail_after_bytes" in payload:
                cfg["failAfterBytes"] = int(fail_after) if fail_after is not None else None
            fail_items = payload.get("failItemIds", payload.get("fail_item_ids"))
            if fail_items is not None:
                if isinstance(fail_items, dict):
                    cfg["failItemIds"] = {str(k): int(v) for k, v in fail_items.items()}
                elif isinstance(fail_items, list):
                    cfg["failItemIds"] = {str(k): int(cfg["failStatus"]) for k in fail_items}
                else:
                    cfg["failItemIds"] = {}
                cfg["failRemaining"] = {}
            fail_count = payload.get("failCount", payload.get("fail_count"))
            if fail_count is not None:
                count_int = max(0, int(fail_count))
                cfg["failRemaining"] = {k: count_int for k in cfg["failItemIds"]}
            return {
                "chunkDelayMs": cfg["chunkDelayMs"],
                "chunkSize": cfg["chunkSize"],
                "failItemIds": dict(cfg["failItemIds"]),
                "failStatus": cfg["failStatus"],
                "failAfterBytes": cfg["failAfterBytes"],
            }

    def get_download_config(self) -> dict:
        with self.lock:
            cfg = self.download_config
            return {
                "chunkDelayMs": cfg["chunkDelayMs"],
                "chunkSize": cfg["chunkSize"],
                "failItemIds": dict(cfg["failItemIds"]),
                "failStatus": cfg["failStatus"],
                "failAfterBytes": cfg["failAfterBytes"],
            }

    def check_download_failure(self, item_id: str) -> int | None:
        with self.lock:
            cfg = self.download_config
            if item_id not in cfg["failItemIds"]:
                return None
            if item_id in cfg["failRemaining"]:
                if cfg["failRemaining"][item_id] <= 0:
                    return None
                cfg["failRemaining"][item_id] -= 1
            return int(cfg["failItemIds"][item_id])

    def get_download_stream_params(self) -> tuple[int, int, int | None]:
        with self.lock:
            cfg = self.download_config
            return (cfg["chunkDelayMs"], cfg["chunkSize"], cfg["failAfterBytes"])

    def open_session(self, item_id: str) -> dict:
        with self.lock:
            self._session_counter += 1
            sid = f"session-{self._session_counter}"
            self.sessions[sid] = item_id
            return {"id": sid, "libraryItemId": item_id}

    @staticmethod
    def _progress_key(item_id: str, episode_id: str | None = None) -> str:
        return f"{item_id}:{episode_id}" if episode_id else item_id

    def _update_progress_locked(
        self,
        item_id: str,
        current_time: float | None = None,
        is_finished: bool | None = None,
        progress: float | None = None,
        duration: float | None = None,
        hide_from_continue_listening: bool | None = None,
        finished_at: int | None = None,
        recompute_progress: bool = False,
        last_update: int | None = None,
        episode_id: str | None = None,
    ) -> dict:
        now_ms = int(time.time() * 1000)
        ep_id = str(episode_id) if episode_id else None
        key = self._progress_key(item_id, ep_id)
        default_duration = float(
            BOOKS_BY_ID.get(item_id, {}).get("duration", AUDIO_DURATION_SEC)
        )
        entry = self.progress.get(key)

        if entry is None:
            # ABS 2.37.1 User.js:798-825 (initial MediaProgress row insert):
            # stamps lastUpdate = Date.now() (ignoring older session.updatedAt)
            # and skips <10s auto-finish on initial row creation.
            eff_duration = (
                float(duration)
                if duration is not None and float(duration) > 0
                else default_duration
            )
            eff_time = float(current_time) if current_time is not None else 0.0
            if progress is not None:
                eff_progress = min(1.0, max(0.0, float(progress)))
            elif recompute_progress and current_time is not None and eff_duration > 0:
                eff_progress = min(1.0, max(0.0, eff_time / eff_duration))
            else:
                eff_progress = 0.0

            if is_finished is not None:
                eff_finished = bool(is_finished)
            elif progress is not None and eff_progress >= 1.0:
                eff_finished = True
            else:
                eff_finished = False

            if eff_finished:
                eff_progress = 1.0
                eff_finished_at = (
                    int(finished_at) if finished_at is not None else now_ms
                )
            else:
                eff_finished_at = None

            prog_id = f"prog-{item_id}-{ep_id}" if ep_id else f"prog-{item_id}"
            entry = {
                "id": prog_id,
                "libraryItemId": item_id,
                "episodeId": ep_id,
                "duration": eff_duration,
                "currentTime": eff_time,
                "isFinished": eff_finished,
                "hideFromContinueListening": (
                    bool(hide_from_continue_listening)
                    if hide_from_continue_listening is not None
                    else False
                ),
                "lastUpdate": now_ms,
                "startedAt": now_ms,
                "finishedAt": eff_finished_at,
                "progress": eff_progress,
            }
            self.progress[key] = entry
            return dict(entry)

        explicit_last_update = (
            int(last_update)
            if last_update is not None and int(last_update) > 0
            else None
        )
        effective_ms = (
            explicit_last_update if explicit_last_update is not None else now_ms
        )
        if duration is not None:
            entry["duration"] = float(duration)

        # ABS 2.37.1 MediaProgress.js:193-214
        unfinished_transition = False
        if is_finished is not None:
            new_finished = bool(is_finished)
            if entry["isFinished"] != new_finished:
                entry["isFinished"] = new_finished
                if new_finished:
                    entry["progress"] = 1.0
                    entry["finishedAt"] = (
                        int(finished_at) if finished_at is not None else effective_ms
                    )
                else:
                    unfinished_transition = True
                    entry["progress"] = 0.0
                    entry["currentTime"] = 0.0
                    entry["finishedAt"] = None
            elif new_finished:
                entry["progress"] = 1.0
                if finished_at is not None:
                    entry["finishedAt"] = int(finished_at)
                elif entry.get("finishedAt") is None:
                    entry["finishedAt"] = effective_ms

        # ABS 2.37.1 MediaProgress.js:216-235
        if progress is not None and not unfinished_transition:
            new_progress = min(1.0, max(0.0, float(progress)))
            if entry["progress"] != new_progress:
                entry["progress"] = new_progress
                if is_finished is None:
                    if new_progress >= 1.0:
                        entry["isFinished"] = True
                        entry["finishedAt"] = effective_ms
                    elif entry["isFinished"]:
                        entry["isFinished"] = False
                        entry["finishedAt"] = None

        # Real-data provenance: ABS 2.37.1 MediaProgress.js:237-248 ignores currentTime
        # on a True->False unfinish transition, auto-finishes within 10s of duration when
        # isFinished is omitted, reverts isFinished if currentTime changes < duration, and
        # NEVER recomputes progress on PATCH (only playback session sync recomputes
        # progress from currentTime / duration).
        if current_time is not None and not unfinished_transition:
            new_time = float(current_time)
            if entry["currentTime"] != new_time:
                entry["currentTime"] = new_time
                if recompute_progress and progress is None and entry["duration"] > 0:
                    entry["progress"] = min(
                        1.0, max(0.0, new_time / entry["duration"])
                    )
                if (
                    is_finished is None
                    and entry["duration"] > 0
                    and entry["duration"] - new_time < 10.0
                ):
                    entry["isFinished"] = True
                    entry["progress"] = 1.0
                    if entry.get("finishedAt") is None:
                        entry["finishedAt"] = effective_ms
                elif entry["isFinished"] and new_time < entry["duration"]:
                    entry["isFinished"] = False
                    entry["finishedAt"] = None

        if hide_from_continue_listening is not None:
            entry["hideFromContinueListening"] = bool(hide_from_continue_listening)

        if explicit_last_update is not None:
            entry["lastUpdate"] = explicit_last_update
        else:
            entry["lastUpdate"] = max(now_ms, int(entry.get("lastUpdate", 0)) + 1)
        return dict(entry)

    def update_progress(
        self,
        item_id: str,
        current_time: float | None = None,
        is_finished: bool | None = None,
        progress: float | None = None,
        duration: float | None = None,
        hide_from_continue_listening: bool | None = None,
        finished_at: int | None = None,
        recompute_progress: bool = False,
        episode_id: str | None = None,
    ) -> dict:
        with self.lock:
            return self._update_progress_locked(
                item_id,
                current_time=current_time,
                is_finished=is_finished,
                progress=progress,
                duration=duration,
                hide_from_continue_listening=hide_from_continue_listening,
                finished_at=finished_at,
                recompute_progress=recompute_progress,
                episode_id=episode_id,
            )

    def sync_local_session(self, session: dict) -> dict:
        # Mirror ABS 2.37.1 PlaybackSessionManager.js:122-214 & User.js:798-825.
        raw_sid = session.get("id")
        has_sid = raw_sid is not None and str(raw_sid) != ""
        sid = str(raw_sid) if has_sid else "local"
        item_id = session.get("libraryItemId")
        if not item_id or str(item_id) not in BOOKS_BY_ID:
            return {
                "id": sid,
                "success": False,
                "error": "Library item not found",
            }

        item_id_str = str(item_id)
        raw_ep = session.get("episodeId")
        ep_id = str(raw_ep) if raw_ep else None
        raw_updated_at = session.get("updatedAt", 0)
        session_updated_at = int(raw_updated_at) if raw_updated_at is not None else 0
        raw_duration = session.get("duration")
        session_duration = (
            float(raw_duration)
            if raw_duration is not None and float(raw_duration) > 0
            else None
        )
        raw_time_listening = session.get("timeListening", 0.0)
        time_listening = (
            float(raw_time_listening) if raw_time_listening is not None else 0.0
        )

        with self.lock:
            if has_sid and sid in self.synced_local_sessions:
                return {"id": sid, "success": True, "progressSynced": False}

            if "currentTime" not in session or session.get("currentTime") is None:
                if has_sid:
                    self.synced_local_sessions[sid] = {
                        "id": sid,
                        "libraryItemId": item_id_str,
                        "episodeId": ep_id,
                        "timeListening": time_listening,
                        "updatedAt": session_updated_at,
                    }
                return {"id": sid, "success": True, "progressSynced": False}

            if has_sid:
                self.synced_local_sessions[sid] = {
                    "id": sid,
                    "libraryItemId": item_id_str,
                    "episodeId": ep_id,
                    "currentTime": float(session["currentTime"]),
                    "timeListening": time_listening,
                    "updatedAt": session_updated_at,
                }

            key = self._progress_key(item_id_str, ep_id)
            existing = self.progress.get(key)
            if existing is not None and session_updated_at < int(
                existing.get("lastUpdate", 0)
            ):
                return {"id": sid, "success": True, "progressSynced": False}

            self._update_progress_locked(
                item_id_str,
                current_time=session.get("currentTime"),
                duration=session_duration,
                recompute_progress=True,
                last_update=session_updated_at if session_updated_at > 0 else None,
                episode_id=ep_id,
            )
            return {"id": sid, "success": True, "progressSynced": True}

    def delete_progress(self, progress_id: str) -> bool:
        with self.lock:
            for item_id, entry in list(self.progress.items()):
                if entry.get("id") == progress_id:
                    del self.progress[item_id]
                    return True
            return False

    def create_bookmark(self, item_id: str, title: str, time_sec: float) -> dict:
        with self.lock:
            bm = {
                "libraryItemId": item_id,
                "time": float(time_sec),
                "title": title,
                "createdAt": int(time.time() * 1000),
            }
            self.bookmarks = [
                x
                for x in self.bookmarks
                if not (
                    x["libraryItemId"] == item_id and int(x["time"]) == int(time_sec)
                )
            ]
            self.bookmarks.append(bm)
            return dict(bm)

    def drop_bookmark(self, item_id: str, total_time: int) -> None:
        with self.lock:
            self.bookmarks = [
                x
                for x in self.bookmarks
                if not (
                    x["libraryItemId"] == item_id and int(x["time"]) == int(total_time)
                )
            ]


def book_to_library_item(
    b: dict,
    updated_at_override: int | None = None,
) -> dict:
    size = media_size_for(b)
    genres = list(b.get("genres", [b["genre"]] if b.get("genre") else []))
    updated_at = (
        updated_at_override
        if updated_at_override is not None
        else b.get("updatedAt", b["addedAt"])
    )
    ctime_ms = updated_at if updated_at_override is not None else b["ctimeMs"]
    mtime_ms = (
        updated_at if updated_at_override is not None else b.get("mtimeMs", updated_at)
    )
    return {
        "id": b["id"],
        "ino": b["ino"],
        "libraryId": b["libraryId"],
        "addedAt": b["addedAt"],
        "updatedAt": updated_at,
        "ctimeMs": ctime_ms,
        "mtimeMs": mtime_ms,
        "size": size,
        "mediaSize": size,
        "media": {
            "numChapters": len(chapters_for(b)),
            "duration": float(b.get("duration", AUDIO_DURATION_SEC)),
            "size": size,
            "metadata": {
                "title": b["title"],
                "subtitle": b.get("subtitle"),
                "seriesName": format_series_name(b),
                "authorName": b["authorName"],
                "authorNameLF": b.get("authorNameLF", b["authorName"]),
                "narratorName": b.get("narrator", ""),
                "genres": genres,
                "publishedYear": b.get("publishedYear", "2026"),
                "publishedDate": b.get("publishedDate"),
                "publisher": b.get("publisher", "Lissen Smart Test Press"),
                "description": b.get("description", ""),
                "isbn": b.get("isbn"),
                "asin": b.get("asin"),
                "language": b.get("language", "English"),
                "explicit": bool(b.get("explicit", False)),
                "abridged": bool(b.get("abridged", False)),
            },
        },
        "collapsedSeries": None,
    }


def book_to_detail(
    b: dict,
    ino_overrides: dict[str, str] | None = None,
    updated_at_override: int | None = None,
) -> dict:
    genres = book_genres(b)
    series = [
        {
            "id": entry["id"],
            "name": entry["name"],
            "sequence": entry.get("sequence", ""),
        }
        for entry in series_entries_for(b)
    ]
    updated_at = (
        updated_at_override
        if updated_at_override is not None
        else b.get("updatedAt", b["addedAt"])
    )
    ctime_ms = updated_at if updated_at_override is not None else b["ctimeMs"]
    mtime_ms = (
        updated_at if updated_at_override is not None else b.get("mtimeMs", updated_at)
    )
    return {
        "id": b["id"],
        "ino": b["ino"],
        "libraryId": b["libraryId"],
        "addedAt": b["addedAt"],
        "updatedAt": updated_at,
        "ctimeMs": ctime_ms,
        "mtimeMs": mtime_ms,
        "media": {
            "duration": float(b.get("duration", AUDIO_DURATION_SEC)),
            "metadata": {
                "title": b["title"],
                "subtitle": b.get("subtitle"),
                "authors": [{"id": b["authorId"], "name": b["authorName"]}],
                "narrators": book_narrators(b),
                "genres": genres,
                "series": series,
                "description": b.get("description", ""),
                "publisher": b.get("publisher", "Lissen Smart Test Press"),
                "publishedYear": b.get("publishedYear", "2026"),
            },
            "audioFiles": [
                {
                    "index": af["index"],
                    "ino": af["ino"],
                    "duration": float(af["duration"]),
                    "metadata": {
                        "filename": af["filename"],
                        "ext": ".wav",
                        "size": len(af["bytes"]),
                    },
                    "metaTags": {"tagTitle": b["title"]},
                    "mimeType": "audio/wav",
                }
                for af in audio_files_for(b, ino_overrides)
            ],
            "chapters": chapters_for(b, ino_overrides),
        },
    }


class QuietThreadingHTTPServer(ThreadingHTTPServer):
    daemon_threads = True

    def handle_error(self, request, client_address) -> None:
        _, exc, _ = sys.exc_info()
        if isinstance(exc, (ConnectionResetError, BrokenPipeError, TimeoutError)):
            return
        super().handle_error(request, client_address)


def make_handler(state: MockAbsState):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt: str, *args) -> None:  # noqa: A002
            if os.environ.get("MOCK_ABS_VERBOSE") == "1":
                sys.stderr.write("[mock-abs] " + (fmt % args) + "\n")

        def _send_json(
            self,
            payload: object,
            status: int = HTTPStatus.OK,
            etag: bool = False,
        ) -> None:
            raw = json.dumps(payload).encode("utf-8")
            tag = weak_etag(raw) if etag and status == HTTPStatus.OK else None
            if tag and etag_matches(self.headers.get("If-None-Match"), tag):
                self.send_response(HTTPStatus.NOT_MODIFIED)
                self.send_header("ETag", tag)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            if tag:
                self.send_header("ETag", tag)
            self.end_headers()
            self.wfile.write(raw)

        def _send_text(
            self,
            text: str,
            status: int = HTTPStatus.OK,
        ) -> None:
            raw = text.encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _send_bytes(
            self,
            data: bytes,
            content_type: str,
            status: int = HTTPStatus.OK,
            head_only: bool = False,
            etag: bool = False,
        ) -> None:
            tag = weak_etag(data) if etag and status == HTTPStatus.OK else None
            if tag and etag_matches(self.headers.get("If-None-Match"), tag):
                self.send_response(HTTPStatus.NOT_MODIFIED)
                self.send_header("ETag", tag)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Accept-Ranges", "bytes")
            if tag:
                self.send_header("ETag", tag)
            self.end_headers()
            if not head_only:
                self.wfile.write(data)

        def _read_json(self) -> object:
            length = int(self.headers.get("Content-Length", "0") or "0")
            if length <= 0:
                return None
            body = self.rfile.read(length)
            try:
                return json.loads(body.decode("utf-8"))
            except Exception:
                return None

        def _write_stream_chunked(
            self,
            data: bytes,
            chunk_delay_ms: int,
            chunk_size: int,
            fail_after_bytes: int | None,
        ) -> None:
            if chunk_delay_ms <= 0 and fail_after_bytes is None:
                self.wfile.write(data)
                return
            sent = 0
            total_len = len(data)
            try:
                while sent < total_len:
                    if fail_after_bytes is not None and sent >= fail_after_bytes:
                        self.close_connection = True
                        return
                    end = min(total_len, sent + chunk_size)
                    if fail_after_bytes is not None:
                        end = min(end, fail_after_bytes)
                    self.wfile.write(data[sent:end])
                    self.wfile.flush()
                    sent = end
                    if sent < total_len and chunk_delay_ms > 0:
                        time.sleep(chunk_delay_ms / 1000.0)
            except (BrokenPipeError, ConnectionResetError):
                self.close_connection = True

        def _serve_audio_with_range(
            self,
            item_id: str,
            file_ino: str,
            head_only: bool = False,
        ) -> None:
            if not head_only:
                fail_status = state.check_download_failure(item_id)
                if fail_status is not None:
                    self._send_json(
                        {"error": f"injected download failure for {item_id}"},
                        fail_status,
                    )
                    return

            audio_bytes = audio_bytes_for(
                item_id, file_ino, state.get_ino_overrides(item_id)
            )
            if audio_bytes is None:
                if head_only:
                    self.send_response(HTTPStatus.NOT_FOUND)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                else:
                    self._send_json(
                        {"error": "Audio file not found"}, HTTPStatus.NOT_FOUND
                    )
                return
            total = len(audio_bytes)
            chunk_delay_ms, chunk_size, fail_after_bytes = (
                state.get_download_stream_params()
            )
            range_hdr = self.headers.get("Range")
            if range_hdr:
                m = re.match(r"^bytes=(\d*)-(\d*)$", range_hdr.strip())
                if m and (m.group(1) or m.group(2)):
                    start_s, end_s = m.group(1), m.group(2)
                    if not start_s:
                        # RFC 9110 suffix-byte-range-spec: bytes=-N
                        suffix = int(end_s)
                        if suffix <= 0:
                            self.send_response(
                                HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE
                            )
                            self.send_header("Content-Range", f"bytes */{total}")
                            self.send_header("Content-Length", "0")
                            self.end_headers()
                            return
                        start = max(0, total - suffix)
                        end = total - 1
                    else:
                        start = int(start_s)
                        end = int(end_s) if end_s else total - 1
                        if start >= total or end < start:
                            self.send_response(
                                HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE
                            )
                            self.send_header("Content-Range", f"bytes */{total}")
                            self.send_header("Content-Length", "0")
                            self.end_headers()
                            return
                        end = min(end, total - 1)
                    chunk = audio_bytes[start : end + 1]
                    self.send_response(HTTPStatus.PARTIAL_CONTENT)
                    self.send_header("Content-Type", "audio/wav")
                    self.send_header("Accept-Ranges", "bytes")
                    self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
                    self.send_header("Content-Length", str(len(chunk)))
                    self.end_headers()
                    if not head_only:
                        self._write_stream_chunked(
                            chunk, chunk_delay_ms, chunk_size, fail_after_bytes
                        )
                    return
                self.send_response(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                self.send_header("Content-Range", f"bytes */{total}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "audio/wav")
            self.send_header("Content-Length", str(total))
            self.send_header("Accept-Ranges", "bytes")
            self.end_headers()
            if not head_only:
                self._write_stream_chunked(
                    audio_bytes, chunk_delay_ms, chunk_size, fail_after_bytes
                )

        def do_HEAD(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path.rstrip("/") or "/"
            state.record_request("HEAD", path, parsed.query)
            m = re.match(r"^/api/items/([^/]+)/file/([^/]+)$", path)
            if m:
                self._serve_audio_with_range(
                    urllib.parse.unquote(m.group(1)),
                    urllib.parse.unquote(m.group(2)),
                    head_only=True,
                )
                return
            m = re.match(r"^/api/items/([^/]+)/cover$", path)
            if m:
                cover = COVERS.get(m.group(1), COVERS["book-1"])
                self._send_bytes(
                    cover, "image/png", HTTPStatus.OK, head_only=True, etag=True
                )
                return
            m = re.match(r"^/api/authors/([^/]+)/image$", path)
            if m:
                cover = AUTHOR_COVERS.get(urllib.parse.unquote(m.group(1)))
                if cover is not None:
                    self._send_bytes(
                        cover, "image/png", HTTPStatus.OK, head_only=True, etag=True
                    )
                    return
            self.send_response(HTTPStatus.NOT_FOUND)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_GET(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path.rstrip("/") or "/"
            qs = urllib.parse.parse_qs(parsed.query)
            state.record_request("GET", path, parsed.query)

            if path == "/__requests":
                self._send_json(state.get_requests())
                return

            if path == "/healthz":
                self._send_json({"ok": True})
                return

            if path == "/__download_config":
                self._send_json(state.get_download_config())
                return

            if path == "/status":
                self._send_json(
                    {
                        "app": "audiobookshelf",
                        "isInit": True,
                        "language": "en-us",
                        "serverVersion": "2.37.1-mock",
                        "authMethods": ["local"],
                        "authFormData": {"authOpenIDButtonText": None},
                    },
                    etag=True,
                )
                return

            if path == "/api/me":
                with state.lock:
                    me_payload = {
                        "mediaProgress": [dict(v) for v in state.progress.values()],
                        "bookmarks": [dict(b) for b in state.bookmarks],
                    }
                self._send_json(me_payload, etag=True)
                return

            m = re.match(r"^/api/me/progress/([^/]+)(?:/([^/]+))?$", path)
            if m:
                item_id = urllib.parse.unquote(m.group(1))
                episode_id = urllib.parse.unquote(m.group(2)) if m.group(2) else None
                key = state._progress_key(item_id, episode_id)
                with state.lock:
                    raw_entry = state.progress.get(key)
                    entry = dict(raw_entry) if raw_entry is not None else None
                if entry is None:
                    self._send_json({"error": "not found"}, HTTPStatus.NOT_FOUND)
                else:
                    self._send_json(entry, etag=True)
                return

            m = re.match(r"^/api/me/bookmarks/([^/]+)$", path)
            if m:
                item_id = urllib.parse.unquote(m.group(1))
                if item_id not in BOOKS_BY_ID:
                    self._send_json({"error": "not found"}, HTTPStatus.NOT_FOUND)
                    return
                with state.lock:
                    item_bookmarks = [
                        dict(b)
                        for b in state.bookmarks
                        if b["libraryItemId"] == item_id
                    ]
                self._send_json({"bookmarks": item_bookmarks}, etag=True)
                return

            if path == "/api/libraries":
                self._send_json(
                    {
                        "libraries": [
                            {
                                "id": LIBRARY_ID,
                                "name": "Audiobooks",
                                "mediaType": "book",
                                "displayOrder": 1,
                            }
                        ]
                    },
                    etag=True,
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}":
                authors_map: dict[str, str] = {}
                series_map: dict[str, str] = {}
                genres_set: set[str] = set()
                for b in BOOKS:
                    authors_map.setdefault(b["authorId"], b["authorName"])
                    for g in b.get("genres", [b["genre"]] if b.get("genre") else []):
                        genres_set.add(g)
                    for s in series_entries_for(b):
                        if s.get("id") and s.get("name"):
                            series_map.setdefault(s["id"], s["name"])
                self._send_json(
                    {
                        "library": {
                            "id": LIBRARY_ID,
                            "name": "Audiobooks",
                            "mediaType": "book",
                            "displayOrder": 1,
                        },
                        "filterdata": {
                            "authors": [
                                {"id": aid, "name": name}
                                for aid, name in sorted(
                                    authors_map.items(), key=lambda kv: kv[1].lower()
                                )
                            ],
                            "genres": sorted(genres_set),
                            "tags": [],
                            "series": [
                                {"id": sid, "name": name}
                                for sid, name in sorted(
                                    series_map.items(), key=lambda kv: kv[1].lower()
                                )
                            ],
                        },
                    },
                    etag=True,
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/personalized":
                book1 = BOOKS_BY_ID["book-1"]
                book1_item = book_to_library_item(book1)
                book5 = BOOKS_BY_ID["book-5"]
                book5_item = book_to_library_item(book5)
                book3 = BOOKS_BY_ID["book-3"]
                book3_series = series_entries_for(book3)[0]
                self._send_json(
                    [
                        {
                            "id": "continue-listening",
                            "labelStringKey": "LabelContinueListening",
                            "entities": [
                                {
                                    "id": book1["id"],
                                    "libraryId": LIBRARY_ID,
                                    "media": {
                                        "id": book1["id"],
                                        "metadata": {
                                            "title": book1["title"],
                                            "subtitle": book1["subtitle"],
                                            "seriesName": book1_item["media"][
                                                "metadata"
                                            ]["seriesName"],
                                            "authorName": book1["authorName"],
                                            "author": book1["authorName"],
                                        },
                                    },
                                },
                                {
                                    "id": book5["id"],
                                    "libraryId": LIBRARY_ID,
                                    "media": {
                                        "id": book5["id"],
                                        "metadata": {
                                            "title": book5["title"],
                                            "subtitle": book5["subtitle"],
                                            "seriesName": book5_item["media"][
                                                "metadata"
                                            ]["seriesName"],
                                            "authorName": book5["authorName"],
                                            "author": book5["authorName"],
                                        },
                                    },
                                },
                            ],
                        },
                        {
                            "id": "continue-series",
                            "labelStringKey": "LabelContinueSeries",
                            "entities": [
                                {
                                    "id": book3["id"],
                                    "libraryId": LIBRARY_ID,
                                    "media": {
                                        "id": book3["id"],
                                        "metadata": {
                                            "title": book3["title"],
                                            "subtitle": book3["subtitle"],
                                            "seriesName": "",
                                            "series": {
                                                "id": book3_series["id"],
                                                "name": book3_series["name"],
                                                "sequence": book3_series["sequence"],
                                            },
                                            "authorName": book3["authorName"],
                                            "author": book3["authorName"],
                                        },
                                    },
                                }
                            ],
                        },
                        {
                            "id": "recent-series",
                            "labelStringKey": "LabelRecentSeries",
                            "type": "series",
                            "entities": [
                                {
                                    "id": "series-1",
                                    "name": "Midnight Tales",
                                    "libraryId": LIBRARY_ID,
                                    "books": [book1_item],
                                }
                            ],
                        },
                        {
                            "id": "newest-authors",
                            "labelStringKey": "LabelNewestAuthors",
                            "type": "authors",
                            "entities": [
                                {
                                    "id": book1["authorId"],
                                    "name": book1["authorName"],
                                    "libraryId": LIBRARY_ID,
                                    "numBooks": 1,
                                }
                            ],
                        },
                    ],
                    etag=True,
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/items":
                desc = qs.get("desc", ["0"])[0] == "1"
                sort_field = (qs.get("sort", ["media.metadata.title"])[0] or "").strip()
                limit = int(qs.get("limit", ["50"])[0] or "50")
                page = int(qs.get("page", ["0"])[0] or "0")
                filter_val = (qs.get("filter", [""])[0] or "").strip()
                collapse_series = qs.get("collapseseries", ["0"])[0] == "1"
                series_filter_id = (
                    decode_series_filter(filter_val) if filter_val else None
                )
                progress_filter = (
                    decode_progress_filter(filter_val) if filter_val else None
                )
                genre_filter = (
                    decode_genres_filter(filter_val) if filter_val else None
                )
                narrator_filter = (
                    decode_narrators_filter(filter_val) if filter_val else None
                )
                if progress_filter is not None:
                    with state.lock:
                        progress_snapshot = {
                            k: dict(v) for k, v in state.progress.items()
                        }
                    eligible_books = [
                        b
                        for b in BOOKS
                        if matches_progress_filter(
                            b["id"], progress_filter, progress_snapshot
                        )
                    ]
                else:
                    eligible_books = list(BOOKS)

                if genre_filter is not None:
                    eligible_books = [
                        b for b in eligible_books if genre_filter in book_genres(b)
                    ]
                if narrator_filter is not None:
                    eligible_books = [
                        b
                        for b in eligible_books
                        if narrator_filter in book_narrators(b)
                    ]

                is_published_year_sort = sort_field in (
                    "media.metadata.publishedYear",
                    "publishedYear",
                )

                def _book_sort_key(b: dict, target_series_id: str | None = None):
                    if sort_field in ("sequence", "book.series.sequence"):
                        seq = None
                        for s in series_entries_for(b):
                            if target_series_id is None or s["id"] == target_series_id:
                                seq = s.get("sequence")
                                break
                        return sequence_sort_key(seq, b["title"])
                    if is_published_year_sort:
                        return published_year_sort_key(
                            b.get("publishedYear"), b["title"].lower(), desc
                        )
                    if sort_field in ("addedAt", "added_at", "ctimeMs", "birthtimeMs"):
                        return (b.get("ctimeMs", b["addedAt"]), b["title"].lower())
                    if sort_field in ("mtimeMs", "updatedAt"):
                        return (
                            b.get("mtimeMs", b.get("updatedAt", b["addedAt"])),
                            b["title"].lower(),
                        )
                    if sort_field in (
                        "media.metadata.authorName",
                        "author",
                        "authorName",
                    ):
                        return (b["authorName"].lower(), b["title"].lower())
                    if sort_field in ("media.duration", "duration"):
                        return (
                            float(b.get("duration", AUDIO_DURATION_SEC)),
                            b["title"].lower(),
                        )
                    return b["title"].lower()

                sort_reverse = False if is_published_year_sort else desc

                if series_filter_id is not None:
                    filtered = [
                        b
                        for b in eligible_books
                        if any(
                            s["id"] == series_filter_id for s in series_entries_for(b)
                        )
                    ]
                    filtered.sort(
                        key=lambda b: _book_sort_key(b, series_filter_id),
                        reverse=sort_reverse,
                    )
                    results = [
                        book_to_library_item(
                            b, state.get_item_updated_at_override(b["id"])
                        )
                        for b in filtered
                    ]
                elif collapse_series:
                    series_groups: dict[str, tuple[str, list[tuple[str, dict]]]] = {}
                    standalones: list[dict] = []
                    for b in eligible_books:
                        entries = series_entries_for(b)
                        if not entries:
                            standalones.append(b)
                            continue
                        for entry in entries:
                            sid = entry["id"]
                            sname = entry["name"]
                            sseq = entry.get("sequence", "")
                            if sid not in series_groups:
                                series_groups[sid] = (sname, [])
                            series_groups[sid][1].append((sseq, b))

                    combined: list[tuple[object, dict]] = []
                    for sid, (sname, members) in series_groups.items():
                        members.sort(
                            key=lambda pair: sequence_sort_key(
                                pair[0], pair[1]["title"]
                            )
                        )
                        first_seq, first_book = members[0]
                        item = book_to_library_item(
                            first_book,
                            state.get_item_updated_at_override(first_book["id"]),
                        )
                        item["collapsedSeries"] = {
                            "id": sid,
                            "name": sname,
                            "nameIgnorePrefix": ignore_prefix(sname),
                            "sequence": first_seq,
                            "numBooks": len(members),
                            "libraryItemIds": [m[1]["id"] for m in members],
                        }
                        if is_published_year_sort:
                            # Real-data provenance: ABS 2.37.1 libraryItemsBookFilters.js:275-276
                            # sorts collapsed series using first_book's publishedYear.
                            skey: object = published_year_sort_key(
                                first_book.get("publishedYear"),
                                ignore_prefix(sname).lower(),
                                desc,
                            )
                        elif sort_field in (
                            "addedAt",
                            "added_at",
                            "ctimeMs",
                            "birthtimeMs",
                        ):
                            skey = (
                                max(
                                    m[1].get("ctimeMs", m[1]["addedAt"])
                                    for m in members
                                ),
                                ignore_prefix(sname).lower(),
                            )
                        elif sort_field in ("mtimeMs", "updatedAt"):
                            skey = (
                                max(
                                    m[1].get(
                                        "mtimeMs",
                                        m[1].get("updatedAt", m[1]["addedAt"]),
                                    )
                                    for m in members
                                ),
                                ignore_prefix(sname).lower(),
                            )
                        else:
                            skey = ignore_prefix(sname).lower()
                        combined.append((skey, item))

                    for b in standalones:
                        item = book_to_library_item(
                            b, state.get_item_updated_at_override(b["id"])
                        )
                        if is_published_year_sort:
                            skey = published_year_sort_key(
                                b.get("publishedYear"), b["title"].lower(), desc
                            )
                        elif sort_field in (
                            "addedAt",
                            "added_at",
                            "ctimeMs",
                            "birthtimeMs",
                        ):
                            skey = (b.get("ctimeMs", b["addedAt"]), b["title"].lower())
                        elif sort_field in ("mtimeMs", "updatedAt"):
                            skey = (
                                b.get("mtimeMs", b.get("updatedAt", b["addedAt"])),
                                b["title"].lower(),
                            )
                        else:
                            skey = b["title"].lower()
                        combined.append((skey, item))

                    combined.sort(key=lambda pair: pair[0], reverse=sort_reverse)
                    results = [pair[1] for pair in combined]
                else:
                    items = list(eligible_books)
                    items.sort(key=lambda b: _book_sort_key(b), reverse=sort_reverse)
                    results = [
                        book_to_library_item(
                            b, state.get_item_updated_at_override(b["id"])
                        )
                        for b in items
                    ]

                if limit <= 0:
                    page_items = results
                else:
                    start = page * limit
                    page_items = results[start : start + limit]
                self._send_json(
                    {"results": page_items, "page": page, "total": len(results)},
                    etag=True,
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/authors":
                desc = qs.get("desc", ["0"])[0] == "1"
                sort_field = (qs.get("sort", ["name"])[0] or "name").strip()
                limit = int(qs.get("limit", ["0"])[0] or "0")
                page = int(qs.get("page", ["0"])[0] or "0")

                author_counts: dict[str, dict] = {}
                for b in BOOKS:
                    aid = b["authorId"]
                    updated_at = b.get("updatedAt", b["addedAt"])
                    rec = author_counts.setdefault(
                        aid,
                        {
                            "id": aid,
                            "name": b["authorName"],
                            "numBooks": 0,
                            "addedAt": b["addedAt"],
                            "updatedAt": updated_at,
                            "imagePath": (
                                f"/metadata/authors/{aid}.png"
                                if aid in AUTHOR_COVERS
                                else None
                            ),
                        },
                    )
                    rec["numBooks"] += 1
                    rec["updatedAt"] = max(rec["updatedAt"], updated_at)

                author_list = list(author_counts.values())
                if sort_field == "numBooks":
                    author_list.sort(
                        key=lambda a: (a["numBooks"], a["name"].lower()), reverse=desc
                    )
                elif sort_field in ("updatedAt", "addedAt"):
                    author_list.sort(
                        key=lambda a: (a[sort_field], a["name"].lower()), reverse=desc
                    )
                else:
                    author_list.sort(key=lambda a: a["name"].lower(), reverse=desc)

                if limit <= 0:
                    page_items = author_list
                else:
                    start = page * limit
                    page_items = author_list[start : start + limit]

                self._send_json(
                    {
                        "results": page_items,
                        "page": page,
                        "total": len(author_list),
                    },
                    etag=True,
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/stats":
                genre_counts: dict[str, int] = {}
                for b in BOOKS:
                    for g in b.get("genres", [b["genre"]] if b.get("genre") else []):
                        genre_counts[g] = genre_counts.get(g, 0) + 1
                self._send_json(
                    {
                        "genresWithCount": [
                            {"genre": g, "count": c}
                            for g, c in sorted(genre_counts.items())
                        ]
                    },
                    etag=True,
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/narrators":
                narrator_counts: dict[str, int] = {}
                for b in BOOKS:
                    n = b.get("narrator", "Local Narrator")
                    narrator_counts[n] = narrator_counts.get(n, 0) + 1
                self._send_json(
                    {
                        "narrators": [
                            {"name": n, "numBooks": c}
                            for n, c in sorted(narrator_counts.items())
                        ]
                    },
                    etag=True,
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/playlists":
                self._send_json({"results": []}, etag=True)
                return

            if path == f"/api/libraries/{LIBRARY_ID}/search":
                q = (qs.get("q", [""])[0] or "").strip().lower()
                matched = (
                    [
                        {"libraryItem": book_to_library_item(b)}
                        for b in BOOKS
                        if q in b["title"].lower() or q in b["authorName"].lower()
                    ]
                    if q
                    else []
                )
                self._send_json(
                    {"book": matched, "authors": [], "series": []}, etag=True
                )
                return

            m = re.match(r"^/api/items/([^/]+)/cover$", path)
            if m:
                cover = COVERS.get(m.group(1), COVERS["book-1"])
                self._send_bytes(cover, "image/png", HTTPStatus.OK, etag=True)
                return

            m = re.match(r"^/api/items/([^/]+)/file/([^/]+)$", path)
            if m:
                self._serve_audio_with_range(
                    urllib.parse.unquote(m.group(1)),
                    urllib.parse.unquote(m.group(2)),
                )
                return

            m = re.match(r"^/api/items/([^/]+)$", path)
            if m:
                book_id = urllib.parse.unquote(m.group(1))
                book = BOOKS_BY_ID.get(book_id)
                if book is None:
                    self._send_json({"error": "not found"}, HTTPStatus.NOT_FOUND)
                else:
                    self._send_json(
                        book_to_detail(
                            book,
                            state.get_ino_overrides(book_id),
                            state.get_item_updated_at_override(book_id),
                        ),
                        etag=True,
                    )
                return

            m = re.match(r"^/api/authors/([^/]+)$", path)
            if m:
                aid = urllib.parse.unquote(m.group(1))
                matching_books = [b for b in BOOKS if b["authorId"] == aid]
                if not matching_books:
                    self._send_json({"error": "not found"}, HTTPStatus.NOT_FOUND)
                    return
                author_name = matching_books[0]["authorName"]
                updated_at = max(
                    b.get("updatedAt", b["addedAt"]) for b in matching_books
                )
                author_books = [book_to_library_item(b) for b in matching_books]
                self._send_json(
                    {
                        "id": aid,
                        "name": author_name,
                        "updatedAt": updated_at,
                        "imagePath": (
                            f"/metadata/authors/{aid}.png"
                            if aid in AUTHOR_COVERS
                            else None
                        ),
                        "libraryItems": author_books,
                    },
                    etag=True,
                )
                return

            m = re.match(r"^/api/authors/([^/]+)/image$", path)
            if m:
                aid = urllib.parse.unquote(m.group(1))
                cover = AUTHOR_COVERS.get(aid)
                if cover is None:
                    self._send_json({"error": "not found"}, HTTPStatus.NOT_FOUND)
                else:
                    self._send_bytes(cover, "image/png", HTTPStatus.OK, etag=True)
                return

            self._send_json({"error": f"unhandled GET {path}"}, HTTPStatus.NOT_FOUND)

        def do_POST(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path.rstrip("/") or "/"
            state.record_request("POST", path, parsed.query)
            raw_payload = self._read_json()
            payload = raw_payload if isinstance(raw_payload, dict) else {}

            if path == "/__reset":
                state.reset()
                self._send_json({"ok": True})
                return

            if path == "/__reset_requests":
                state.reset_requests()
                self._send_json({"ok": True})
                return

            if path == "/__mutate_ino":
                item_id = payload.get("itemId", payload.get("item_id"))
                if not item_id:
                    self._send_json(
                        {"error": "itemId is required"}, HTTPStatus.BAD_REQUEST
                    )
                    return
                mapping = state.mutate_ino(str(item_id), payload.get("suffix"))
                if mapping is None:
                    self._send_json(
                        {"error": "Library item not found"}, HTTPStatus.NOT_FOUND
                    )
                    return
                self._send_json(mapping)
                return

            if path == "/__download_config":
                self._send_json(state.set_download_config(payload))
                return

            if path == "/login":
                username = str(payload.get("username", ""))
                password = str(payload.get("password", ""))
                if username != "demo" or password != "demo":
                    self._send_json(
                        {"error": "Invalid username or password"},
                        HTTPStatus.UNAUTHORIZED,
                    )
                    return
                self._send_json(
                    {
                        "user": {
                            "id": USER_ID,
                            "username": username,
                            "token": ACCESS_TOKEN,
                            "accessToken": ACCESS_TOKEN,
                            "refreshToken": REFRESH_TOKEN,
                        },
                        "userDefaultLibraryId": LIBRARY_ID,
                    }
                )
                return

            if path == "/auth/refresh":
                self._send_json(
                    {
                        "user": {
                            "id": USER_ID,
                            "username": "demo",
                            "token": ACCESS_TOKEN,
                            "accessToken": ACCESS_TOKEN,
                            "refreshToken": REFRESH_TOKEN,
                        },
                        "userDefaultLibraryId": LIBRARY_ID,
                    }
                )
                return

            if path == "/api/authorize":
                self._send_json(
                    {
                        "user": {"username": "demo"},
                        "serverSettings": {
                            "version": "2.37.1-mock",
                            "buildNumber": "1",
                        },
                    }
                )
                return

            if path == "/api/items/batch/get":
                ids = payload.get("libraryItemIds", [])
                items = [
                    book_to_library_item(
                        BOOKS_BY_ID[i], state.get_item_updated_at_override(i)
                    )
                    for i in ids
                    if i in BOOKS_BY_ID
                ]
                self._send_json({"libraryItems": items})
                return

            m = re.match(r"^/api/items/([^/]+)/play(?:/([^/]+))?$", path)
            if m:
                self._send_json(state.open_session(m.group(1)))
                return

            m = re.match(r"^/api/session/([^/]+)/sync$", path)
            if m:
                sid = m.group(1)
                with state.lock:
                    item_id = state.sessions.get(sid, BOOKS[0]["id"])
                if "currentTime" in payload:
                    state.update_progress(
                        item_id,
                        current_time=payload.get("currentTime"),
                        recompute_progress=True,
                    )
                self._send_json({})
                return

            if path == "/api/session/local-all":
                sessions = payload.get("sessions", [])
                if not isinstance(sessions, list):
                    sessions = []
                results = []
                for sess in sessions:
                    if not isinstance(sess, dict):
                        continue
                    results.append(state.sync_local_session(sess))
                self._send_json({"results": results})
                return

            m = re.match(r"^/api/me/item/([^/]+)/bookmark$", path)
            if m:
                bm = state.create_bookmark(
                    m.group(1),
                    str(payload.get("title", "Bookmark")),
                    float(payload.get("time", 0.0)),
                )
                self._send_json(bm)
                return

            self._send_json({"error": f"unhandled POST {path}"}, HTTPStatus.NOT_FOUND)

        def do_PATCH(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path.rstrip("/") or "/"
            state.record_request("PATCH", path, parsed.query)
            raw_payload = self._read_json()

            if path == "/api/me/progress/batch/update":
                if not isinstance(raw_payload, list) or len(raw_payload) == 0:
                    self._send_text("Bad Request", HTTPStatus.BAD_REQUEST)
                    return
                for entry in raw_payload:
                    if not isinstance(entry, dict):
                        continue
                    item_id = entry.get("libraryItemId")
                    if not item_id:
                        continue
                    state.update_progress(
                        str(item_id),
                        current_time=entry.get("currentTime"),
                        is_finished=entry.get("isFinished"),
                        progress=entry.get("progress"),
                        duration=entry.get("duration"),
                        hide_from_continue_listening=entry.get(
                            "hideFromContinueListening"
                        ),
                        finished_at=entry.get("finishedAt"),
                        episode_id=entry.get("episodeId"),
                    )
                self._send_text("OK", HTTPStatus.OK)
                return

            m = re.match(r"^/api/me/progress/([^/]+)(?:/([^/]+))?$", path)
            if m:
                payload = raw_payload if isinstance(raw_payload, dict) else {}
                item_id = urllib.parse.unquote(m.group(1))
                episode_id = urllib.parse.unquote(m.group(2)) if m.group(2) else None
                state.update_progress(
                    item_id,
                    current_time=payload.get("currentTime"),
                    is_finished=payload.get("isFinished"),
                    progress=payload.get("progress"),
                    duration=payload.get("duration"),
                    hide_from_continue_listening=payload.get(
                        "hideFromContinueListening"
                    ),
                    finished_at=payload.get("finishedAt"),
                    episode_id=episode_id,
                )
                self._send_text("OK", HTTPStatus.OK)
                return

            self._send_json({"error": f"unhandled PATCH {path}"}, HTTPStatus.NOT_FOUND)

        def do_DELETE(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path.rstrip("/") or "/"
            state.record_request("DELETE", path, parsed.query)
            m = re.match(r"^/api/me/progress/([^/]+)$", path)
            if m:
                if state.delete_progress(urllib.parse.unquote(m.group(1))):
                    self._send_text("OK", HTTPStatus.OK)
                else:
                    self._send_json({"error": "not found"}, HTTPStatus.NOT_FOUND)
                return
            m = re.match(r"^/api/me/item/([^/]+)/bookmark/(\d+)$", path)
            if m:
                state.drop_bookmark(m.group(1), int(m.group(2)))
                self._send_json({})
                return
            self._send_json({"error": f"unhandled DELETE {path}"}, HTTPStatus.NOT_FOUND)

    return Handler


def run_selftest() -> None:
    state = MockAbsState()
    server = QuietThreadingHTTPServer(("127.0.0.1", 0), make_handler(state))
    port = server.server_address[1]
    t = threading.Thread(target=server.serve_forever, daemon=True)
    t.start()
    base = f"http://127.0.0.1:{port}"
    try:

        def req(
            method: str,
            path: str,
            body: object | None = None,
            headers: dict | None = None,
        ):
            data = json.dumps(body).encode("utf-8") if body is not None else None
            hdrs = {"Content-Type": "application/json"}
            if headers:
                hdrs.update(headers)
            r = urllib.request.Request(
                base + path, data=data, headers=hdrs, method=method
            )
            try:
                with urllib.request.urlopen(r, timeout=5) as resp:
                    return resp.status, resp.read(), dict(resp.headers)
            except urllib.error.HTTPError as err:
                return err.code, err.read(), dict(err.headers)

        st, raw, _ = req("GET", "/healthz")
        assert st == 200 and json.loads(raw)["ok"] is True
        st, raw, _ = req("GET", "/status")
        assert st == 200 and json.loads(raw)["authMethods"] == ["local"]
        st, _, _ = req("POST", "/login", {"username": "demo", "password": "wrong"})
        assert st == 401
        st, raw, _ = req("POST", "/login", {"username": "demo", "password": "demo"})
        assert st == 200 and json.loads(raw)["user"]["accessToken"] == ACCESS_TOKEN
        st, raw, _ = req("GET", "/api/libraries")
        assert st == 200 and json.loads(raw)["libraries"][0]["id"] == LIBRARY_ID
        st, raw, hdrs = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=25&page=0&sort=media.metadata.title&desc=0",
        )
        library_items = json.loads(raw)["results"]
        assert st == 200 and len(library_items) == len(BOOKS)
        assert hdrs.get("ETag", "").startswith('W/"')
        etag_items = hdrs["ETag"]
        st_304, raw_304, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=25&page=0&sort=media.metadata.title&desc=0",
            headers={"If-None-Match": etag_items},
        )
        assert st_304 == 304 and raw_304 == b""
        num_chapters = {
            item["id"]: item["media"]["numChapters"] for item in library_items
        }
        assert num_chapters["book-1"] == 5
        assert num_chapters["book-2"] == 2
        assert num_chapters["book-3"] == 6
        assert num_chapters["book-4"] == 3
        assert num_chapters["book-9"] == 0

        # limit=0 returns all items with full minified metadata
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=title&desc=0&minified=1&collapseseries=0",
        )
        all_items = json.loads(raw)["results"]
        assert st == 200 and len(all_items) == len(BOOKS) and len(all_items) >= 12
        assert all_items[0]["id"] == "book-1"
        assert all_items[-1]["id"] == "book-3"
        assert all(item.get("libraryId") == LIBRARY_ID for item in all_items)
        assert all("addedAt" in item and "updatedAt" in item for item in all_items)
        assert all("ctimeMs" in item and "mtimeMs" in item for item in all_items)
        assert all("mediaSize" in item for item in all_items)
        assert all("duration" in item["media"] for item in all_items)
        items_by_id = {item["id"]: item for item in all_items}
        assert items_by_id["book-5"]["media"]["metadata"]["seriesName"] == ""
        assert (
            items_by_id["book-6"]["media"]["metadata"]["seriesName"]
            == "Fred, the Vampire Accountant #01"
        )
        assert (
            items_by_id["book-7"]["media"]["metadata"]["seriesName"]
            == "Secret Histories (Eddie Drood) #12, Nightside #13"
        )
        assert (
            items_by_id["book-10"]["media"]["metadata"]["seriesName"]
            == "Star Wars: The New Jedi Order #01"
        )
        assert (
            items_by_id["book-11"]["media"]["metadata"]["seriesName"]
            == "Star Wars: The New Jedi Order #1-19"
        )
        assert (
            items_by_id["book-12"]["media"]["metadata"]["seriesName"]
            == "Portal to Xibalbá #1"
        )

        # Series filter + sequence sorting
        series_filter = "series." + base64.b64encode(b"series-1").decode()
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=sequence&desc=0&minified=1&collapseseries=0&filter={series_filter}",
        )
        series_items = json.loads(raw)["results"]
        assert st == 200 and [item["id"] for item in series_items] == [
            "book-1",
            "book-2",
            "book-4",
        ]

        # Comma-series filter & two-series book filters
        fred_filter = "series." + base64.b64encode(b"series-fred").decode()
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=sequence&desc=0&minified=1&filter={fred_filter}",
        )
        assert st == 200 and [item["id"] for item in json.loads(raw)["results"]] == [
            "book-6"
        ]
        eddie_filter = "series." + base64.b64encode(b"series-eddie-drood").decode()
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=sequence&desc=0&minified=1&filter={eddie_filter}",
        )
        assert st == 200 and [item["id"] for item in json.loads(raw)["results"]] == [
            "book-7"
        ]
        nightside_filter = "series." + base64.b64encode(b"series-nightside").decode()
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=sequence&desc=0&minified=1&filter={nightside_filter}",
        )
        assert st == 200 and [item["id"] for item in json.loads(raw)["results"]] == [
            "book-7"
        ]
        njo_filter = "series." + base64.b64encode(b"series-sw-njo").decode()
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=sequence&desc=0&minified=1&filter={njo_filter}",
        )
        assert st == 200 and [item["id"] for item in json.loads(raw)["results"]] == [
            "book-10",
            "book-11",
        ]
        xibalba_filter = "series." + base64.b64encode(b"series-xibalba").decode()
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=sequence&desc=0&minified=1&filter={xibalba_filter}",
        )
        assert st == 200 and [item["id"] for item in json.loads(raw)["results"]] == [
            "book-12"
        ]

        # collapseseries=1 returns collapsed series + standalone books
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=title&desc=0&minified=1&collapseseries=1",
        )
        collapsed = json.loads(raw)["results"]
        assert st == 200
        collapsed_series = {
            item["collapsedSeries"]["id"]: item["collapsedSeries"]
            for item in collapsed
            if item.get("collapsedSeries") is not None
        }
        standalone_ids = {
            item["id"] for item in collapsed if item.get("collapsedSeries") is None
        }
        assert collapsed_series["series-1"]["libraryItemIds"] == [
            "book-1",
            "book-2",
            "book-4",
        ]
        assert collapsed_series["series-1"]["numBooks"] == 3
        assert collapsed_series["series-2"]["libraryItemIds"] == ["book-3"]
        assert (
            collapsed_series["series-fred"]["name"] == "Fred, the Vampire Accountant"
        )
        assert collapsed_series["series-eddie-drood"]["libraryItemIds"] == ["book-7"]
        assert collapsed_series["series-nightside"]["libraryItemIds"] == ["book-7"]
        assert collapsed_series["series-sw-njo"]["libraryItemIds"] == [
            "book-10",
            "book-11",
        ]
        assert collapsed_series["series-xibalba"]["name"] == "Portal to Xibalbá"
        assert {"book-5", "book-8", "book-9"}.issubset(standalone_ids)

        # Published year sort (flat + collapseseries=1 using first_book["publishedYear"])
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=media.metadata.publishedYear&desc=0&minified=1&collapseseries=0",
        )
        year_asc_items = json.loads(raw)["results"]
        assert st == 200 and [item["id"] for item in year_asc_items[:4]] == [
            "book-10",
            "book-11",
            "book-6",
            "book-7",
        ]
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=media.metadata.publishedYear&desc=1&minified=1&collapseseries=0",
        )
        year_desc_items = json.loads(raw)["results"]
        assert st == 200 and [item["id"] for item in year_desc_items[-4:]] == [
            "book-7",
            "book-6",
            "book-11",
            "book-10",
        ]
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=media.metadata.publishedYear&desc=0&minified=1&collapseseries=1",
        )
        year_collapsed_asc = json.loads(raw)["results"]
        assert st == 200 and [
            item["collapsedSeries"]["id"] for item in year_collapsed_asc[:4]
        ] == [
            "series-sw-njo",
            "series-fred",
            "series-nightside",
            "series-eddie-drood",
        ]
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=media.metadata.publishedYear&desc=1&minified=1&collapseseries=1",
        )
        year_collapsed_desc = json.loads(raw)["results"]
        assert st == 200 and [
            item["collapsedSeries"]["id"] for item in year_collapsed_desc[-2:]
        ] == [
            "series-fred",
            "series-sw-njo",
        ]

        # Authors endpoint: distinct author-3 vs author-11, A-Z sorting, pagination, real /api/authors/{id} name & wire order, 200 vs 404 images
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/authors?limit=4&page=0&sort=name&desc=0",
        )
        authors_p0 = json.loads(raw)
        assert (
            st == 200
            and authors_p0["page"] == 0
            and authors_p0["total"] == 11
            and len(authors_p0["results"]) == 4
        )
        assert [a["name"] for a in authors_p0["results"]] == [
            "Ada Marsh",
            "Clara Vance",
            "Drew Hayes",
            "Elena Vance",
        ]
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/authors?limit=4&page=2&sort=name&desc=0",
        )
        authors_p2 = json.loads(raw)
        assert (
            st == 200
            and authors_p2["page"] == 2
            and [a["name"] for a in authors_p2["results"]]
            == ["R. A. Salvatore", "Simon R. Green", "Washington Irving"]
        )
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/authors?limit=4&page=3&sort=name&desc=0",
        )
        assert st == 200 and json.loads(raw)["results"] == []
        st, raw, _ = req("GET", "/api/authors/author-3?include=items")
        author3_payload = json.loads(raw)
        assert (
            st == 200
            and author3_payload["name"] == "Ada Marsh"
            and [i["id"] for i in author3_payload["libraryItems"]] == ["book-4"]
        )
        st, raw, _ = req("GET", "/api/authors/author-11?include=items")
        author11_payload = json.loads(raw)
        assert (
            st == 200
            and author11_payload["name"] == "Fixture Author"
            and [i["id"] for i in author11_payload["libraryItems"]] == ["book-3"]
        )
        st, raw, _ = req("GET", "/api/authors/author-9?include=items")
        author9_payload = json.loads(raw)
        assert (
            st == 200
            and author9_payload["name"] == "R. A. Salvatore"
            and author9_payload["updatedAt"] == 1700000900000
            and [i["id"] for i in author9_payload["libraryItems"]]
            == ["book-11", "book-10"]
        )
        st, _, _ = req("GET", "/api/authors/nonexistent-author")
        assert st == 404
        st, author9_img, author9_hdrs = req("GET", "/api/authors/author-9/image?width=400")
        assert (
            st == 200
            and author9_img.startswith(b"\x89PNG")
            and author9_hdrs.get("ETag", "").startswith('W/"')
        )
        st_head_9, _, _ = req("HEAD", "/api/authors/author-9/image")
        assert st_head_9 == 200
        st_no_img, _, _ = req("GET", "/api/authors/author-3/image")
        assert st_no_img == 404
        st_head_no_img, _, _ = req("HEAD", "/api/authors/author-3/image")
        assert st_head_no_img == 404

        # Personalized shelves: continue-listening (series book-1 + standalone book-5), continue-series, media-less shelves
        st, raw, hdrs = req("GET", f"/api/libraries/{LIBRARY_ID}/personalized")
        assert st == 200 and hdrs.get("ETag", "").startswith('W/"')
        shelves = {s["id"]: s for s in json.loads(raw)}
        cl_entities = shelves["continue-listening"]["entities"]
        assert [e["id"] for e in cl_entities] == ["book-1", "book-5"]
        assert cl_entities[0]["media"]["metadata"]["seriesName"].startswith(
            "Midnight Tales"
        )
        assert cl_entities[1]["media"]["metadata"]["seriesName"] == ""
        assert shelves["continue-series"]["entities"][0]["media"]["metadata"][
            "series"
        ] == {"id": "series-2", "name": "Midnight Tales II", "sequence": "1"}
        assert (
            shelves["continue-series"]["entities"][0]["media"]["metadata"]["seriesName"]
            == ""
        )
        assert shelves["recent-series"]["labelStringKey"] == "LabelRecentSeries"
        assert "media" not in shelves["recent-series"]["entities"][0]
        assert shelves["newest-authors"]["labelStringKey"] == "LabelNewestAuthors"
        assert "media" not in shelves["newest-authors"]["entities"][0]

        # Zero-chapter book with valid audioFiles (real ABS 2.37.1 provenance: 291/1943 books)
        st, raw, _ = req("GET", "/api/items/book-9")
        book9_detail = json.loads(raw)
        assert (
            st == 200
            and book9_detail["media"]["chapters"] == []
            and len(book9_detail["media"]["audioFiles"]) == 1
            and book9_detail["media"]["audioFiles"][0]["duration"] == float(AUDIO_DURATION_SEC)
        )
        st, raw, hdrs = req(
            "GET",
            "/api/items/book-9/file/file-book-9-main",
            headers={"Range": "bytes=0-43"},
        )
        assert st == 206 and len(raw) == 44 and raw[:4] == b"RIFF"

        # Untouched books return 404 after startup/reset; active Continue Listening books remain primed
        st, _, _ = req("GET", "/api/me/progress/book-2")
        assert st == 404
        st, _, _ = req("GET", "/api/me/progress/book-9")
        assert st == 404
        st, raw, _ = req("GET", "/api/me/progress/book-1")
        assert st == 200 and json.loads(raw)["currentTime"] == 0.0
        st, raw, _ = req("GET", "/api/me/progress/book-5")
        assert st == 200 and json.loads(raw)["currentTime"] == 0.0

        # Multi-file book detail & second file streaming
        st, raw, _ = req("GET", "/api/items/book-8")
        book8_detail = json.loads(raw)
        assert st == 200 and len(book8_detail["media"]["audioFiles"]) == 2
        st, raw, hdrs = req("HEAD", "/api/items/book-8/file/file-book-8-part2")
        assert (
            st == 200
            and raw == b""
            and int(hdrs["Content-Length"])
            == book8_detail["media"]["audioFiles"][1]["metadata"]["size"]
        )

        # Distinct cover for book-4 + weak ETag / 304 on cover
        st, cover1, _ = req("GET", "/api/items/book-1/cover")
        st4, cover4, hdrs4 = req("GET", "/api/items/book-4/cover")
        assert st == 200 and st4 == 200 and cover4.startswith(b"\x89PNG")
        assert cover4 != cover1
        assert hdrs4.get("ETag", "").startswith('W/"')
        st4_304, raw4_304, _ = req(
            "GET", "/api/items/book-4/cover", headers={"If-None-Match": hdrs4["ETag"]}
        )
        assert st4_304 == 304 and raw4_304 == b""

        # ABS 2.37.1 progress wire parity (text/plain "OK", 400 on empty batch, MediaProgress.js:245, DELETE)
        st, raw, _ = req("PATCH", "/api/me/progress/batch/update", [])
        assert st == 400
        # Prime book-2 with currentTime=50.0, then verify MediaProgress.js:245 trap
        st, raw, hdrs = req(
            "PATCH", "/api/me/progress/book-2", {"currentTime": 50.0, "progress": 0.5}
        )
        assert st == 200 and raw == b"OK" and hdrs.get("Content-Type", "").startswith("text/plain")
        st, raw, _ = req(
            "PATCH", "/api/me/progress/book-2", {"isFinished": True, "currentTime": 0.0}
        )
        assert st == 200 and raw == b"OK"
        st, raw, _ = req("GET", "/api/me/progress/book-2")
        assert st == 200 and json.loads(raw)["isFinished"] is False

        # Re-prime book-2 to 50.0, then mark finished cleanly via batch/update without currentTime
        st, raw, _ = req(
            "PATCH", "/api/me/progress/book-2", {"currentTime": 50.0, "progress": 0.5}
        )
        assert st == 200 and raw == b"OK"
        st, raw, hdrs = req(
            "PATCH",
            "/api/me/progress/batch/update",
            [{"libraryItemId": "book-2", "isFinished": True}],
        )
        assert st == 200 and raw == b"OK" and hdrs.get("Content-Type", "").startswith("text/plain")
        st, raw, me_hdrs = req("GET", "/api/me/progress/book-2")
        assert st == 200 and json.loads(raw)["isFinished"] is True
        etag_before = me_hdrs["ETag"]
        # Un-finishing a finished book resets currentTime and progress to 0.0
        st, raw, _ = req("PATCH", "/api/me/progress/book-2", {"isFinished": False})
        assert st == 200 and raw == b"OK"
        st, raw, me_hdrs2 = req("GET", "/api/me/progress/book-2")
        prog_after_unfinish = json.loads(raw)
        assert (
            st == 200
            and prog_after_unfinish["currentTime"] == 0.0
            and prog_after_unfinish["progress"] == 0.0
            and prog_after_unfinish["isFinished"] is False
        )
        assert me_hdrs2["ETag"] != etag_before

        # ABS 2.37.1 MediaProgress.js:206/237 trap: PATCH {"isFinished": false, "currentTime": 0.0}
        # on an already-unfinished in-progress book MUST leave progress stale (never recompute on PATCH).
        st, raw, _ = req(
            "PATCH", "/api/me/progress/book-2", {"currentTime": 50.0, "progress": 0.5}
        )
        assert st == 200 and raw == b"OK"
        st, raw, _ = req(
            "PATCH", "/api/me/progress/book-2", {"isFinished": False, "currentTime": 0.0}
        )
        assert st == 200 and raw == b"OK"
        st, raw, _ = req("GET", "/api/me/progress/book-2")
        stale_prog = json.loads(raw)
        assert (
            st == 200
            and stale_prog["isFinished"] is False
            and stale_prog["currentTime"] == 0.0
            and abs(stale_prog["progress"] - 0.5) < 1e-6
        )

        # In-progress reset via currentTime=0.0, progress=0.0 + DELETE /api/me/progress/{id}
        st, raw, _ = req(
            "PATCH", "/api/me/progress/book-2", {"currentTime": 50.0, "progress": 0.5}
        )
        assert st == 200 and raw == b"OK"
        st, raw, _ = req(
            "PATCH", "/api/me/progress/book-2", {"currentTime": 0.0, "progress": 0.0}
        )
        assert st == 200 and raw == b"OK"
        st, raw, _ = req("GET", "/api/me/progress/book-2")
        prog_obj = json.loads(raw)
        assert (
            st == 200
            and prog_obj["currentTime"] == 0.0
            and prog_obj["progress"] == 0.0
            and prog_obj["isFinished"] is False
        )
        prog_id = prog_obj.get("id")
        assert prog_id
        st, _, _ = req("DELETE", f"/api/me/progress/{prog_id}")
        assert st == 200
        st, _, _ = req("DELETE", f"/api/me/progress/{prog_id}")
        assert st == 404
        st, _, _ = req("GET", "/api/me/progress/book-2")
        assert st == 404
        st, raw, _ = req("GET", "/api/me")
        assert st == 200 and all(
            p["libraryItemId"] != "book-2" for p in json.loads(raw)["mediaProgress"]
        )

        # Per-test /__download_config failure (including transient failCount) + delay hooks and reset in /__reset
        st, raw, _ = req(
            "POST",
            "/__download_config",
            {
                "failItemIds": {"book-2": 503},
                "failCount": 1,
                "chunkDelayMs": 5,
                "chunkSize": 1024,
            },
        )
        assert st == 200 and json.loads(raw)["chunkDelayMs"] == 5
        st, _, _ = req("GET", "/api/items/book-2/file/file-book-2-main")
        assert st == 503
        st, raw, _ = req(
            "GET",
            "/api/items/book-2/file/file-book-2-main",
            headers={"Range": "bytes=0-43"},
        )
        assert st == 206 and len(raw) == 44
        st, raw, _ = req(
            "GET",
            "/api/items/book-1/file/file-book-1-main",
            headers={"Range": "bytes=0-2047"},
        )
        assert st == 206 and len(raw) == 2048
        st, _, _ = req("POST", "/__reset")
        assert st == 200
        st, raw, _ = req("GET", "/__download_config")
        assert (
            st == 200
            and json.loads(raw)["chunkDelayMs"] == 0
            and json.loads(raw)["failItemIds"] == {}
        )
        st, raw, _ = req(
            "GET",
            "/api/items/book-2/file/file-book-2-main",
            headers={"Range": "bytes=0-43"},
        )
        assert st == 206 and len(raw) == 44
        st, raw, _ = req("GET", "/api/items/book-1")
        detail = json.loads(raw)
        assert st == 200 and [
            (c["start"], c["end"]) for c in detail["media"]["chapters"]
        ] == [
            (0.0, 150.0),
            (150.0, 220.0),
            (220.0, 250.0),
            (250.0, 275.0),
            (275.0, 300.0),
        ]
        st, raw, _ = req("GET", "/api/items/book-2")
        book2_detail = json.loads(raw)
        assert (
            st == 200
            and len(book2_detail["media"]["chapters"]) == 2
            and book2_detail["media"]["chapters"][1]["end"] == 300.0
        )
        st, raw, _ = req("GET", "/api/items/book-3")
        pathological = json.loads(raw)["media"]["chapters"]
        assert st == 200 and len(pathological) == 6
        assert pathological[1]["end"] < pathological[1]["start"]  # inverted span
        starts = [c["start"] for c in pathological]
        assert starts != sorted(starts)  # unsorted
        assert pathological[0]["end"] > pathological[2]["start"]  # overlap
        assert pathological[3]["end"] == pathological[3]["start"]  # zero-length mark
        assert len({c["id"] for c in pathological}) < len(pathological)  # duplicate id
        assert pathological[-1]["end"] < AUDIO_DURATION_SEC  # short of the audio
        st, raw, _ = req("GET", "/api/items/book-4")
        gap_chapters = json.loads(raw)["media"]["chapters"]
        assert st == 200 and [(c["start"], c["end"]) for c in gap_chapters] == [
            (0.0, 90.0),
            (130.0, 220.0),
            (220.0, 300.0),
        ]
        st, raw, _ = req("POST", "/api/items/book-1/play", {"deviceInfo": {}})
        sid = json.loads(raw)["id"]
        assert st == 200 and sid
        st, _, _ = req(
            "POST",
            f"/api/session/{sid}/sync",
            {"currentTime": 12.5, "timeListened": 5.0},
        )
        assert st == 200
        st, raw, _ = req("GET", "/api/me/progress/book-1")
        sync_prog = json.loads(raw)
        assert (
            st == 200
            and abs(sync_prog["currentTime"] - 12.5) < 1e-6
            and abs(sync_prog["progress"] - (12.5 / AUDIO_DURATION_SEC)) < 1e-6
        )
        st, raw, _ = req(
            "POST",
            "/api/session/local-all",
            {"sessions": [{"id": "local-1", "libraryItemId": "book-4", "currentTime": 60.0}]},
        )
        local_res1 = json.loads(raw)["results"][0]
        assert (
            st == 200
            and local_res1["success"] is True
            and local_res1["progressSynced"] is True
        )
        st, raw, _ = req("GET", "/api/me/progress/book-4")
        local_prog = json.loads(raw)
        assert (
            st == 200
            and abs(local_prog["currentTime"] - 60.0) < 1e-6
            and abs(local_prog["progress"] - (60.0 / AUDIO_DURATION_SEC)) < 1e-6
        )
        # Stale offline session (updatedAt < lastUpdate) MUST be ignored; newer session applies
        last_upd = local_prog["lastUpdate"]
        st, raw, _ = req(
            "POST",
            "/api/session/local-all",
            {
                "sessions": [
                    {
                        "id": "local-stale",
                        "libraryItemId": "book-4",
                        "currentTime": 15.0,
                        "updatedAt": last_upd - 1000,
                    }
                ]
            },
        )
        stale_res = json.loads(raw)["results"][0]
        assert (
            st == 200
            and stale_res["success"] is True
            and stale_res["progressSynced"] is False
        )
        st, raw, _ = req("GET", "/api/me/progress/book-4")
        stale_check = json.loads(raw)
        assert (
            st == 200
            and abs(stale_check["currentTime"] - 60.0) < 1e-6
            and stale_check["lastUpdate"] == last_upd
        )
        st, raw, _ = req(
            "POST",
            "/api/session/local-all",
            {
                "sessions": [
                    {
                        "id": "local-fresh",
                        "libraryItemId": "book-4",
                        "currentTime": 90.0,
                        "updatedAt": last_upd + 1000,
                    }
                ]
            },
        )
        fresh_res = json.loads(raw)["results"][0]
        assert (
            st == 200
            and fresh_res["success"] is True
            and fresh_res["progressSynced"] is True
        )
        st, raw, _ = req("GET", "/api/me/progress/book-4")
        fresh_check = json.loads(raw)
        assert (
            st == 200
            and abs(fresh_check["currentTime"] - 90.0) < 1e-6
            and abs(fresh_check["progress"] - (90.0 / AUDIO_DURATION_SEC)) < 1e-6
            and fresh_check["lastUpdate"] == last_upd + 1000
        )
        # ABS 2.37.1 PlaybackSessionManager.js:122-214 & User.js:798-825 parity:
        # 1) Unknown libraryItemId rejected with {"id", "success": false, "error": "Library item not found"}
        st, raw, _ = req(
            "POST",
            "/api/session/local-all",
            {
                "sessions": [
                    {
                        "id": "local-missing-item",
                        "libraryItemId": "book-does-not-exist",
                        "currentTime": 10.0,
                        "updatedAt": int(time.time() * 1000),
                    }
                ]
            },
        )
        missing_res = json.loads(raw)["results"][0]
        assert st == 200 and missing_res == {
            "id": "local-missing-item",
            "success": False,
            "error": "Library item not found",
        }
        st, _, _ = req("GET", "/api/me/progress/book-does-not-exist")
        assert st == 404

        # 2) session.id deduplication: replaying an already-synced session id returns success without re-applying
        st, raw, _ = req(
            "POST",
            "/api/session/local-all",
            {
                "sessions": [
                    {
                        "id": "local-1",
                        "libraryItemId": "book-4",
                        "currentTime": 140.0,
                        "updatedAt": last_upd + 5000,
                        "timeListening": 99.0,
                    }
                ]
            },
        )
        dup_res = json.loads(raw)["results"][0]
        assert (
            st == 200
            and dup_res["id"] == "local-1"
            and dup_res["success"] is True
            and dup_res["progressSynced"] is False
        )
        st, raw, _ = req("GET", "/api/me/progress/book-4")
        assert st == 200 and abs(json.loads(raw)["currentTime"] - 90.0) < 1e-6

        # Intra-batch duplicate session.id also deduplicates cleanly
        st, raw, _ = req(
            "POST",
            "/api/session/local-all",
            {
                "sessions": [
                    {
                        "id": "local-dup-batch",
                        "libraryItemId": "book-4",
                        "currentTime": 110.0,
                        "updatedAt": last_upd + 6000,
                    },
                    {
                        "id": "local-dup-batch",
                        "libraryItemId": "book-4",
                        "currentTime": 180.0,
                        "updatedAt": last_upd + 7000,
                    },
                ]
            },
        )
        dup_batch_res = json.loads(raw)["results"]
        assert (
            st == 200
            and len(dup_batch_res) == 2
            and dup_batch_res[0]["success"] is True
            and dup_batch_res[0]["progressSynced"] is True
            and dup_batch_res[1]["success"] is True
            and dup_batch_res[1]["progressSynced"] is False
        )
        st, raw, _ = req("GET", "/api/me/progress/book-4")
        assert st == 200 and abs(json.loads(raw)["currentTime"] - 110.0) < 1e-6

        # 3) Initial row insert stamps lastUpdate = now (ignoring older session.updatedAt):
        #    Ascending past-timestamped batch on untouched book-3 gets stuck on the older session (30s)
        #    because the first insert stamps lastUpdate = now, causing the second past session to fail staleness.
        past_base_ms = int(time.time() * 1000) - 600_000
        before_asc_ms = int(time.time() * 1000)
        st, raw, _ = req(
            "POST",
            "/api/session/local-all",
            {
                "sessions": [
                    {
                        "id": "local-asc-1",
                        "libraryItemId": "book-3",
                        "currentTime": 30.0,
                        "startedAt": past_base_ms,
                        "updatedAt": past_base_ms + 60_000,
                    },
                    {
                        "id": "local-asc-2",
                        "libraryItemId": "book-3",
                        "currentTime": 75.0,
                        "startedAt": past_base_ms + 120_000,
                        "updatedAt": past_base_ms + 540_000,
                    },
                ]
            },
        )
        after_asc_ms = int(time.time() * 1000)
        asc_batch_results = json.loads(raw)["results"]
        assert (
            st == 200
            and len(asc_batch_results) == 2
            and asc_batch_results[0]["success"] is True
            and asc_batch_results[0]["progressSynced"] is True
            and asc_batch_results[1]["success"] is True
            and asc_batch_results[1]["progressSynced"] is False
        )
        st, raw, _ = req("GET", "/api/me/progress/book-3")
        asc_prog = json.loads(raw)
        assert (
            st == 200
            and abs(asc_prog["currentTime"] - 30.0) < 1e-6
            and before_asc_ms <= asc_prog["lastUpdate"] <= after_asc_ms
        )

        # 4) Descending past-timestamped batch on untouched book-6 applies the newest session first (75s),
        #    stamps lastUpdate = now, and rejects the older session (30s) with progressSynced=False (stats only).
        before_desc_ms = int(time.time() * 1000)
        st, raw, _ = req(
            "POST",
            "/api/session/local-all",
            {
                "sessions": [
                    {
                        "id": "local-desc-2",
                        "libraryItemId": "book-6",
                        "currentTime": 75.0,
                        "startedAt": past_base_ms + 120_000,
                        "updatedAt": past_base_ms + 540_000,
                    },
                    {
                        "id": "local-desc-1",
                        "libraryItemId": "book-6",
                        "currentTime": 30.0,
                        "startedAt": past_base_ms,
                        "updatedAt": past_base_ms + 60_000,
                    },
                ]
            },
        )
        after_desc_ms = int(time.time() * 1000)
        desc_batch_results = json.loads(raw)["results"]
        assert (
            st == 200
            and len(desc_batch_results) == 2
            and desc_batch_results[0]["success"] is True
            and desc_batch_results[0]["progressSynced"] is True
            and desc_batch_results[1]["success"] is True
            and desc_batch_results[1]["progressSynced"] is False
        )
        st, raw, _ = req("GET", "/api/me/progress/book-6")
        desc_prog = json.loads(raw)
        assert (
            st == 200
            and abs(desc_prog["currentTime"] - 75.0) < 1e-6
            and before_desc_ms <= desc_prog["lastUpdate"] <= after_desc_ms
        )

        # 5) Brand-new row insert skips <10s auto-finish (User.js:798-825), while subsequent update triggers it
        st, raw, _ = req(
            "POST",
            "/api/session/local-all",
            {
                "sessions": [
                    {
                        "id": "local-near-end-init",
                        "libraryItemId": "book-7",
                        "currentTime": 295.0,
                        "updatedAt": past_base_ms + 60_000,
                    }
                ]
            },
        )
        assert (
            st == 200
            and json.loads(raw)["results"][0]["success"] is True
            and json.loads(raw)["results"][0]["progressSynced"] is True
        )
        st, raw, _ = req("GET", "/api/me/progress/book-7")
        book7_init = json.loads(raw)
        assert (
            st == 200
            and abs(book7_init["currentTime"] - 295.0) < 1e-6
            and book7_init["isFinished"] is False
            and book7_init["finishedAt"] is None
        )
        st, _, _ = req("PATCH", "/api/me/progress/book-10", {"currentTime": 295.0})
        assert st == 200
        st, raw, _ = req("GET", "/api/me/progress/book-10")
        book10_init = json.loads(raw)
        assert (
            st == 200
            and abs(book10_init["currentTime"] - 295.0) < 1e-6
            and book10_init["isFinished"] is False
            and book10_init["finishedAt"] is None
        )
        st, _, _ = req("PATCH", "/api/me/progress/book-10", {"currentTime": 296.0})
        assert st == 200
        st, raw, _ = req("GET", "/api/me/progress/book-10")
        book10_upd = json.loads(raw)
        assert (
            st == 200
            and book10_upd["isFinished"] is True
            and book10_upd["progress"] == 1.0
            and book10_upd["finishedAt"] is not None
        )

        # 6) Episode-scoped progress rows do not collide across distinct episodeIds
        st, raw, _ = req(
            "POST",
            "/api/session/local-all",
            {
                "sessions": [
                    {
                        "id": "local-ep-1",
                        "libraryItemId": "book-12",
                        "episodeId": "ep-1",
                        "currentTime": 45.0,
                        "updatedAt": past_base_ms + 60_000,
                    },
                    {
                        "id": "local-ep-2",
                        "libraryItemId": "book-12",
                        "episodeId": "ep-2",
                        "currentTime": 80.0,
                        "updatedAt": past_base_ms + 60_000,
                    },
                ]
            },
        )
        ep_res = json.loads(raw)["results"]
        assert (
            st == 200
            and ep_res[0]["progressSynced"] is True
            and ep_res[1]["progressSynced"] is True
        )
        st, raw, _ = req("GET", "/api/me/progress/book-12/ep-1")
        assert st == 200 and abs(json.loads(raw)["currentTime"] - 45.0) < 1e-6
        st, raw, _ = req("GET", "/api/me/progress/book-12/ep-2")
        assert st == 200 and abs(json.loads(raw)["currentTime"] - 80.0) < 1e-6

        # Progress filter wire parity (all 4 values, collapseseries=1, progressVersion + ETag,
        # 1-PATCH True->False zeroing currentTime, <10s auto-finish, finishedAt overwrite)
        st, _, _ = req("POST", "/__reset")
        assert st == 200

        def _prog_filter(value: str) -> str:
            return "progress." + base64.b64encode(value.encode("utf-8")).decode("ascii")

        not_finished_f = _prog_filter("not-finished")
        finished_f = _prog_filter("finished")
        in_progress_f = _prog_filter("in-progress")
        not_started_f = _prog_filter("not-started")
        all_book_ids = {b["id"] for b in BOOKS}

        # Baseline after reset: book-1/book-5 primed at 0.0, others untouched -> all not-finished & not-started
        st, raw, nf_hdrs1 = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={not_finished_f}&progressVersion=1001",
        )
        assert st == 200
        assert {i["id"] for i in json.loads(raw)["results"]} == all_book_ids
        etag_nf1 = nf_hdrs1["ETag"]
        st_304, _, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={not_finished_f}&progressVersion=1001",
            headers={"If-None-Match": etag_nf1},
        )
        assert st_304 == 304
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={not_started_f}",
        )
        assert st == 200 and {i["id"] for i in json.loads(raw)["results"]} == all_book_ids
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={finished_f}",
        )
        assert st == 200 and json.loads(raw)["results"] == []
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={in_progress_f}",
        )
        assert st == 200 and json.loads(raw)["results"] == []

        # Mark book-3 finished (sole member of series-2) and set book-2 in-progress (40s, member of series-1)
        st, _, _ = req("PATCH", "/api/me/progress/book-3", {"currentTime": 40.0})
        assert st == 200
        st, _, _ = req("PATCH", "/api/me/progress/book-3", {"isFinished": True})
        assert st == 200
        st, _, _ = req("PATCH", "/api/me/progress/book-2", {"currentTime": 40.0})
        assert st == 200

        # progressVersion + ETag invalidation after PATCH
        st, raw, nf_hdrs2 = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={not_finished_f}&progressVersion=1002",
            headers={"If-None-Match": etag_nf1},
        )
        assert st == 200 and nf_hdrs2["ETag"] != etag_nf1
        assert {i["id"] for i in json.loads(raw)["results"]} == all_book_ids - {"book-3"}
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={finished_f}",
        )
        assert st == 200 and {i["id"] for i in json.loads(raw)["results"]} == {"book-3"}
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={in_progress_f}",
        )
        assert st == 200 and {i["id"] for i in json.loads(raw)["results"]} == {"book-2"}
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={not_started_f}",
        )
        assert st == 200 and {i["id"] for i in json.loads(raw)["results"]} == all_book_ids - {
            "book-2",
            "book-3",
        }

        # collapseseries=1 + progress filter drops series whose members all fail the filter
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&collapseseries=1&filter={not_finished_f}",
        )
        assert st == 200
        nf_collapsed = json.loads(raw)["results"]
        nf_series_ids = {
            i["collapsedSeries"]["id"]
            for i in nf_collapsed
            if i.get("collapsedSeries") is not None
        }
        assert "series-2" not in nf_series_ids and "series-1" in nf_series_ids
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&collapseseries=1&filter={finished_f}",
        )
        assert st == 200
        fin_collapsed = json.loads(raw)["results"]
        assert len(fin_collapsed) == 1
        assert fin_collapsed[0]["collapsedSeries"]["id"] == "series-2"
        assert fin_collapsed[0]["collapsedSeries"]["libraryItemIds"] == ["book-3"]
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&collapseseries=1&filter={in_progress_f}",
        )
        assert st == 200
        ip_collapsed = json.loads(raw)["results"]
        assert len(ip_collapsed) == 1
        assert ip_collapsed[0]["collapsedSeries"]["id"] == "series-1"
        assert ip_collapsed[0]["collapsedSeries"]["libraryItemIds"] == ["book-2"]
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&collapseseries=1&filter={not_started_f}",
        )
        assert st == 200
        ns_collapsed = {
            i["collapsedSeries"]["id"]: i["collapsedSeries"]
            for i in json.loads(raw)["results"]
            if i.get("collapsedSeries") is not None
        }
        assert "series-2" not in ns_collapsed
        assert ns_collapsed["series-1"]["libraryItemIds"] == ["book-1", "book-4"]

        # 1-PATCH {"isFinished": false, "currentTime": 40} on finished book zeroes currentTime & ignores finishedAt
        st, _, _ = req(
            "PATCH",
            "/api/me/progress/book-3",
            {"isFinished": False, "currentTime": 40.0, "finishedAt": 1700000000000},
        )
        assert st == 200
        st, raw, _ = req("GET", "/api/me/progress/book-3")
        unfin_one_patch = json.loads(raw)
        assert (
            st == 200
            and unfin_one_patch["isFinished"] is False
            and unfin_one_patch["currentTime"] == 0.0
            and unfin_one_patch["progress"] == 0.0
            and unfin_one_patch["finishedAt"] is None
        )

        # <10s auto-finish on currentTime update when isFinished is omitted (290s stays unfinished, 291s finishes)
        st, _, _ = req("PATCH", "/api/me/progress/book-2", {"currentTime": 290.0})
        assert st == 200
        st, raw, _ = req("GET", "/api/me/progress/book-2")
        assert st == 200 and json.loads(raw)["isFinished"] is False
        st, _, _ = req("PATCH", "/api/me/progress/book-2", {"currentTime": 291.0})
        assert st == 200
        st, raw, _ = req("GET", "/api/me/progress/book-2")
        auto_fin = json.loads(raw)
        assert (
            st == 200
            and auto_fin["isFinished"] is True
            and auto_fin["progress"] == 1.0
            and auto_fin["finishedAt"] is not None
        )

        # finishedAt overwrite while already finished
        st, _, _ = req(
            "PATCH",
            "/api/me/progress/book-2",
            {"isFinished": True, "finishedAt": 1712345678901},
        )
        assert st == 200
        st, raw, _ = req("GET", "/api/me/progress/book-2")
        fin_overwrite = json.loads(raw)
        assert (
            st == 200
            and fin_overwrite["isFinished"] is True
            and fin_overwrite["finishedAt"] == 1712345678901
        )
        st, _, _ = req(
            "PATCH",
            "/api/me/progress/book-2",
            {"isFinished": True, "finishedAt": 1723456789012},
        )
        assert st == 200
        st, raw, _ = req("GET", "/api/me/progress/book-2")
        assert st == 200 and json.loads(raw)["finishedAt"] == 1723456789012
        st, raw, _ = req("GET", "/api/items/book-1/cover")
        assert st == 200 and raw.startswith(b"\x89PNG")
        st, raw, hdrs = req("HEAD", "/api/items/book-1/file/file-book-1-main")
        assert (
            st == 200 and raw == b"" and int(hdrs["Content-Length"]) == len(WAV_BYTES)
        )
        st, raw, hdrs = req(
            "GET",
            "/api/items/book-1/file/file-book-1-main",
            headers={"Range": "bytes=0-43"},
        )
        assert (
            st == 206 and len(raw) == 44 and raw[:4] == b"RIFF" and raw[8:12] == b"WAVE"
        )
        st, raw, hdrs = req(
            "GET",
            "/api/items/book-1/file/file-book-1-main",
            headers={"Range": "bytes=-16"},
        )
        assert (
            st == 206
            and len(raw) == 16
            and hdrs["Content-Range"].endswith(f"/{len(WAV_BYTES)}")
        )
        st, _, _ = req(
            "GET",
            "/api/items/book-1/file/file-book-1-main",
            headers={"Range": "bytes=999999999-"},
        )
        assert st == 416
        st, raw, _ = req(
            "POST", "/api/me/item/book-1/bookmark", {"time": 12, "title": "Last Awake"}
        )
        assert st == 200 and json.loads(raw)["title"] == "Last Awake"
        st, raw, _ = req("GET", "/api/me/bookmarks/book-1")
        bms = json.loads(raw)["bookmarks"]
        assert st == 200 and len(bms) == 1 and bms[0]["title"] == "Last Awake"
        st, raw, _ = req("GET", "/api/me/bookmarks/book-2")
        assert st == 200 and json.loads(raw)["bookmarks"] == []
        st, _, _ = req("GET", "/api/me/bookmarks/nonexistent-book")
        assert st == 404
        st, _, _ = req("POST", "/__reset")
        assert st == 200
        st, raw, _ = req("GET", "/api/me/progress/book-1")
        assert st == 200 and json.loads(raw)["currentTime"] == 0.0
        st, raw, _ = req("GET", "/api/me/progress/book-5")
        assert st == 200 and json.loads(raw)["currentTime"] == 0.0
        st, _, _ = req("GET", "/api/me/progress/book-2")
        assert st == 404
        st, _, _ = req("GET", "/api/me/progress/book-4")
        assert st == 404
        st, raw, _ = req("GET", "/api/me")
        assert st == 200 and json.loads(raw)["bookmarks"] == []
        st, raw, _ = req("GET", "/api/me/bookmarks/book-1")
        assert st == 200 and json.loads(raw)["bookmarks"] == []

        # Genres & narrators base64 filter decoding
        def _b64_filter(prefix: str, value: str) -> str:
            return prefix + base64.b64encode(value.encode("utf-8")).decode("ascii")

        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={_b64_filter('genres.', 'Urban Fantasy')}",
        )
        assert st == 200 and {i["id"] for i in json.loads(raw)["results"]} == {
            "book-6",
            "book-7",
        }
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={_b64_filter('genres.', 'Mystery')}",
        )
        assert st == 200 and [i["id"] for i in json.loads(raw)["results"]] == ["book-7"]
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={_b64_filter('genres.', 'Science Fiction')}",
        )
        assert st == 200 and {i["id"] for i in json.loads(raw)["results"]} == {
            "book-5",
            "book-10",
            "book-11",
        }
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={_b64_filter('genres.', 'Nonexistent Genre')}",
        )
        empty_genre = json.loads(raw)
        assert st == 200 and empty_genre["results"] == [] and empty_genre["total"] == 0

        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={_b64_filter('narrators.', 'Marc Thompson')}",
        )
        assert st == 200 and {i["id"] for i in json.loads(raw)["results"]} == {
            "book-10",
            "book-11",
        }
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&collapseseries=1&filter={_b64_filter('narrators.', 'Marc Thompson')}",
        )
        marc_collapsed = json.loads(raw)["results"]
        assert (
            st == 200
            and len(marc_collapsed) == 1
            and marc_collapsed[0]["collapsedSeries"]["id"] == "series-sw-njo"
            and marc_collapsed[0]["collapsedSeries"]["libraryItemIds"]
            == ["book-10", "book-11"]
        )
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={_b64_filter('narrators.', 'Kirby Heyborne')}",
        )
        assert st == 200 and [i["id"] for i in json.loads(raw)["results"]] == ["book-6"]
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&filter={_b64_filter('narrators.', 'Nonexistent Narrator')}",
        )
        assert st == 200 and json.loads(raw)["results"] == []

        # Request recording (GET /__requests) and reset (POST /__reset_requests)
        st, raw, _ = req("POST", "/__reset_requests")
        assert st == 200 and json.loads(raw) == {"ok": True}
        st, raw, _ = req("GET", "/__requests")
        assert st == 200 and json.loads(raw) == []

        st, _, _ = req(
            "GET", f"/api/libraries/{LIBRARY_ID}/items?limit=5&page=0&sort=title"
        )
        assert st == 200
        st, _, _ = req("HEAD", "/api/items/book-1/cover")
        assert st == 200
        st, _, _ = req("PATCH", "/api/me/progress/book-1", {"currentTime": 10.0})
        assert st == 200

        st, raw1, _ = req("GET", "/__requests")
        req_log1 = json.loads(raw1)
        st2, raw2, _ = req("GET", "/__requests")
        req_log2 = json.loads(raw2)
        # Polling /__requests itself must not pollute recorded entries
        assert st == 200 and st2 == 200 and req_log1 == req_log2 and len(req_log1) == 3
        assert [(r["method"], r["path"], r["query"]) for r in req_log1] == [
            ("GET", f"/api/libraries/{LIBRARY_ID}/items", "limit=5&page=0&sort=title"),
            ("HEAD", "/api/items/book-1/cover", ""),
            ("PATCH", "/api/me/progress/book-1", ""),
        ]
        assert all(isinstance(r["timestamp"], int) and r["timestamp"] > 0 for r in req_log1)
        st, raw, _ = req("POST", "/__reset_requests")
        assert st == 200 and json.loads(raw) == {"ok": True}
        st, raw, _ = req("GET", "/__requests")
        assert st == 200 and json.loads(raw) == []

        # POST /__mutate_ino: deterministic inode drift + 404 on stale ino + chapter id sync + reset
        st, _, _ = req("POST", "/__mutate_ino", {})
        assert st == 400
        st, _, _ = req("POST", "/__mutate_ino", {"itemId": "nonexistent-book"})
        assert st == 404

        st, orig_b1_raw, orig_b1_hdrs = req("GET", "/api/items/book-1")
        assert st == 200
        orig_b1 = json.loads(orig_b1_raw)
        orig_b1_etag = orig_b1_hdrs["ETag"]

        st, raw, _ = req("POST", "/__mutate_ino", {"itemId": "book-1"})
        mut1 = json.loads(raw)
        assert st == 200 and mut1 == {"file-book-1-main": "file-book-1-main-m1"}
        st, raw, mut_b1_hdrs = req("GET", "/api/items/book-1")
        b1_after_mut1 = json.loads(raw)
        assert (
            st == 200
            and b1_after_mut1["media"]["audioFiles"][0]["ino"] == "file-book-1-main-m1"
            and mut_b1_hdrs["ETag"] != orig_b1_etag
            and b1_after_mut1["updatedAt"] > orig_b1["updatedAt"]
            and b1_after_mut1["ctimeMs"] == b1_after_mut1["updatedAt"]
            and b1_after_mut1["ctimeMs"] > orig_b1["ctimeMs"]
        )
        st, raw_list_mut1, _ = req(
            "GET", f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0"
        )
        b1_list_mut1 = next(
            i for i in json.loads(raw_list_mut1)["results"] if i["id"] == "book-1"
        )
        assert (
            st == 200
            and b1_list_mut1["updatedAt"] == b1_after_mut1["updatedAt"]
            and b1_list_mut1["ctimeMs"] == b1_after_mut1["ctimeMs"]
        )
        st_old_get, _, _ = req("GET", "/api/items/book-1/file/file-book-1-main")
        assert st_old_get == 404
        st_old_head, _, _ = req("HEAD", "/api/items/book-1/file/file-book-1-main")
        assert st_old_head == 404
        st_new_get, raw_new, _ = req(
            "GET",
            "/api/items/book-1/file/file-book-1-main-m1",
            headers={"Range": "bytes=0-43"},
        )
        assert st_new_get == 206 and len(raw_new) == 44 and raw_new[:4] == b"RIFF"

        # Explicit suffix mutation
        st, raw, _ = req(
            "POST", "/__mutate_ino", {"itemId": "book-1", "suffix": "remount2"}
        )
        assert st == 200 and json.loads(raw) == {
            "file-book-1-main-m1": "file-book-1-main-remount2"
        }
        st, raw_mut2, _ = req("GET", "/api/items/book-1")
        b1_after_mut2 = json.loads(raw_mut2)
        assert (
            st == 200
            and b1_after_mut2["updatedAt"] > b1_after_mut1["updatedAt"]
            and b1_after_mut2["ctimeMs"] == b1_after_mut2["updatedAt"]
        )
        st, _, _ = req("HEAD", "/api/items/book-1/file/file-book-1-main-m1")
        assert st == 404
        st, _, new_hdrs = req("HEAD", "/api/items/book-1/file/file-book-1-main-remount2")
        assert st == 200 and int(new_hdrs["Content-Length"]) == len(WAV_BYTES)

        # Multi-file book-8 mutation updates all audioFiles deterministically
        st, raw, _ = req("POST", "/__mutate_ino", {"itemId": "book-8"})
        mut8 = json.loads(raw)
        assert st == 200 and mut8 == {
            "file-book-8-part1": "file-book-8-part1-m2",
            "file-book-8-part2": "file-book-8-part2-m2",
        }
        st, raw, _ = req("GET", "/api/items/book-8")
        assert st == 200 and [
            af["ino"] for af in json.loads(raw)["media"]["audioFiles"]
        ] == ["file-book-8-part1-m2", "file-book-8-part2-m2"]
        st, _, _ = req("HEAD", "/api/items/book-8/file/file-book-8-part2")
        assert st == 404
        st, _, b8_hdrs = req("HEAD", "/api/items/book-8/file/file-book-8-part2-m2")
        assert st == 200 and int(b8_hdrs["Content-Length"]) == len(HALF_WAV_BYTES)

        # Chapter-less book-9 mutation + chapter-id-matching-ino helper check
        st, raw, _ = req("POST", "/__mutate_ino", {"itemId": "book-9"})
        assert st == 200 and json.loads(raw) == {"file-book-9-main": "file-book-9-main-m3"}
        st, raw, _ = req("GET", "/api/items/book-9")
        b9_mut = json.loads(raw)
        assert (
            st == 200
            and b9_mut["media"]["chapters"] == []
            and b9_mut["media"]["audioFiles"][0]["ino"] == "file-book-9-main-m3"
        )
        synthetic_book = {
            "id": "synthetic-ino-ch",
            "chapters": [{"id": "orig-ino", "start": 0.0, "end": 10.0, "title": "Ch"}],
        }
        assert chapters_for(synthetic_book, {"orig-ino": "orig-ino-m1"})[0]["id"] == "orig-ino-m1"

        # /__reset restores original inos and clears recorded request log
        st, _, _ = req("POST", "/__reset")
        assert st == 200
        st, raw, _ = req("GET", "/__requests")
        assert st == 200 and json.loads(raw) == []
        st, raw, _ = req("GET", "/api/items/book-1")
        b1_reset = json.loads(raw)
        assert (
            st == 200
            and b1_reset["media"]["audioFiles"][0]["ino"] == "file-book-1-main"
            and b1_reset["updatedAt"] == orig_b1["updatedAt"]
            and b1_reset["ctimeMs"] == orig_b1["ctimeMs"]
        )
        st, _, _ = req("HEAD", "/api/items/book-1/file/file-book-1-main")
        assert st == 200

        print("mock_abs_server selftest PASS")
    finally:
        server.shutdown()
        server.server_close()


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Local mock Audiobookshelf server for emulator UI/E2E tests"
    )
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=0)
    parser.add_argument("--port-file", default="")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        run_selftest()
        return

    state = MockAbsState()
    server = QuietThreadingHTTPServer((args.host, args.port), make_handler(state))
    bound_port = server.server_address[1]

    if args.port_file:
        port_name = os.path.basename(os.path.normpath(args.port_file))
        if (
            args.port_file.endswith(os.sep)
            or port_name in ("", ".", "..")
            or os.path.isdir(os.path.abspath(args.port_file))
        ):
            raise SystemExit("--port-file must name a file")
        port_dir = os.path.dirname(os.path.abspath(args.port_file))
        final_port_file = os.path.join(port_dir, port_name)
        fd, tmp_port_file = tempfile.mkstemp(prefix=f".{port_name}.tmp.", dir=port_dir)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                fh.write(f"{bound_port}\n")
                fh.flush()
                os.fsync(fh.fileno())
            os.replace(tmp_port_file, final_port_file)
        except BaseException:
            if os.path.exists(tmp_port_file):
                os.remove(tmp_port_file)
            raise
    print(f"MOCK_ABS_PORT={bound_port}", flush=True)

    def _handle_sig(_signum, _frame):
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _handle_sig)
    signal.signal(signal.SIGINT, _handle_sig)

    try:
        server.serve_forever()
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
