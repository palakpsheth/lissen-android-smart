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
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SAMPLE_RATE = 24_000
AUDIO_DURATION_SEC = 300
AUDIO_NUM_SAMPLES = SAMPLE_RATE * AUDIO_DURATION_SEC


def build_wav_bytes() -> bytes:
    """Generate a gentle 300s 24 kHz 16-bit mono PCM WAV (220 Hz low-amplitude tone)."""
    data_size = AUDIO_NUM_SAMPLES * 2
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
    # 1-second periodic chunk repeated AUDIO_DURATION_SEC times so generation takes <5 ms
    one_sec = bytearray(SAMPLE_RATE * 2)
    for i in range(SAMPLE_RATE):
        sample = int(1200 * math.sin(2.0 * math.pi * 220.0 * i / SAMPLE_RATE))
        struct.pack_into("<h", one_sec, i * 2, sample)
    return header + bytes(one_sec) * AUDIO_DURATION_SEC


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


WAV_BYTES = build_wav_bytes()
COVERS = {
    "book-1": build_cover_png((235, 118, 52)),
    "book-2": build_cover_png((56, 114, 178)),
    "book-3": build_cover_png((120, 160, 90)),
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


def chapters_for(b: dict) -> list:
    if b["id"] == "book-3":
        return list(PATHOLOGICAL_CHAPTERS)
    if b.get("chapters"):
        return list(b["chapters"])
    return [
        {"id": "0", "start": 0.0, "end": 150.0, "title": "1 - Evening Calm"},
        {
            "id": "1",
            "start": 150.0,
            "end": float(AUDIO_DURATION_SEC),
            "title": "2 - Deep Sleep",
        },
    ]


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
        "ctimeMs": 1700000000000,
        "title": "A Sleepy Hollow Journey",
        "subtitle": "Smart Timer Verification Edition",
        "authorId": "author-1",
        "authorName": "Washington Irving",
        "narrator": "Local Narrator",
        "genre": "Classic",
        "seriesId": "series-1",
        "seriesName": "Midnight Tales",
        "seriesSeq": "1",
        "description": "Deterministic two-chapter audiobook for Lissen Smart KVM UI/E2E verification.",
        "fileIno": "file-book-1-main",
        "filename": "sleepy_hollow.wav",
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
        "id": "book-2",
        "ino": "1002",
        "libraryId": LIBRARY_ID,
        "addedAt": 1700000100000,
        "ctimeMs": 1700000100000,
        "title": "Zephyr Night Stories",
        "subtitle": "Second Verification Volume",
        "authorId": "author-2",
        "authorName": "Clara Vance",
        "narrator": "Local Narrator",
        "genre": "Fiction",
        "seriesId": "series-1",
        "seriesName": "Midnight Tales",
        "seriesSeq": "2",
        "description": "Second deterministic test audiobook for E2E library and progress checks.",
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
        "ctimeMs": 1699999900000,
        "title": "Middle Night Gaps",
        "subtitle": "Gapped Chapters Edition",
        "authorId": "author-3",
        "authorName": "Ada Marsh",
        "narrator": "Local Narrator",
        "genre": "Fiction",
        "seriesId": "series-1",
        "seriesName": "Midnight Tales",
        "seriesSeq": "3",
        "description": "Deterministic three-chapter audiobook whose marks leave a 40 s gap.",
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
        "ctimeMs": 1700000200000,
        "title": "Zzz Pathological Chapters",
        "subtitle": "Inconsistent Chapter Metadata",
        "authorId": "author-3",
        "authorName": "Fixture Author",
        "narrator": "Local Narrator",
        "genre": "Fiction",
        "seriesId": "series-1",
        "seriesName": "Midnight Tales",
        "seriesSeq": "3",
        "description": "Deterministic audiobook with inconsistent chapter metadata.",
        "fileIno": "file-book-3-main",
        "filename": "pathological.wav",
    },
]
BOOKS_BY_ID = {b["id"]: b for b in BOOKS}


class MockAbsState:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.progress: dict[str, dict] = {}
        self.bookmarks: list[dict] = []
        self.sessions: dict[str, str] = {}
        self._session_counter = 0
        self.reset()

    def reset(self) -> None:
        with self.lock:
            now_ms = int(time.time() * 1000)
            self.progress = {
                b["id"]: {
                    "libraryItemId": b["id"],
                    "episodeId": None,
                    "currentTime": 0.0,
                    "isFinished": False,
                    "lastUpdate": now_ms,
                    "progress": 0.0,
                }
                for b in BOOKS
            }
            self.bookmarks = []
            self.sessions = {}
            self._session_counter = 0

    def open_session(self, item_id: str) -> dict:
        with self.lock:
            self._session_counter += 1
            sid = f"session-{self._session_counter}"
            self.sessions[sid] = item_id
            return {"id": sid, "libraryItemId": item_id}

    def update_progress(
        self,
        item_id: str,
        current_time: float | None = None,
        is_finished: bool | None = None,
    ) -> dict:
        with self.lock:
            entry = self.progress.setdefault(
                item_id,
                {
                    "libraryItemId": item_id,
                    "episodeId": None,
                    "currentTime": 0.0,
                    "isFinished": False,
                    "lastUpdate": int(time.time() * 1000),
                    "progress": 0.0,
                },
            )
            if current_time is not None:
                entry["currentTime"] = float(current_time)
                entry["progress"] = min(
                    1.0, max(0.0, float(current_time) / AUDIO_DURATION_SEC)
                )
            if is_finished is not None:
                entry["isFinished"] = bool(is_finished)
            entry["lastUpdate"] = int(time.time() * 1000)
            return dict(entry)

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


def book_to_library_item(b: dict) -> dict:
    return {
        "id": b["id"],
        "media": {
            "numChapters": len(chapters_for(b)),
            "metadata": {
                "title": b["title"],
                "subtitle": b["subtitle"],
                "seriesName": f"{b['seriesName']} #{b['seriesSeq']}",
                "authorName": b["authorName"],
            },
        },
        "collapsedSeries": None,
    }


def book_to_detail(b: dict) -> dict:
    return {
        "id": b["id"],
        "ino": b["ino"],
        "libraryId": b["libraryId"],
        "addedAt": b["addedAt"],
        "ctimeMs": b["ctimeMs"],
        "media": {
            "metadata": {
                "title": b["title"],
                "subtitle": b["subtitle"],
                "authors": [{"id": b["authorId"], "name": b["authorName"]}],
                "narrators": [b["narrator"]],
                "genres": [b["genre"]],
                "series": [
                    {
                        "id": b["seriesId"],
                        "name": b["seriesName"],
                        "sequence": b["seriesSeq"],
                    }
                ],
                "description": b["description"],
                "publisher": "Lissen Smart Test Press",
                "publishedYear": "2026",
            },
            "audioFiles": [
                {
                    "index": 1,
                    "ino": b["fileIno"],
                    "duration": float(AUDIO_DURATION_SEC),
                    "metadata": {
                        "filename": b["filename"],
                        "ext": ".wav",
                        "size": len(WAV_BYTES),
                    },
                    "metaTags": {"tagTitle": b["title"]},
                    "mimeType": "audio/wav",
                }
            ],
            "chapters": chapters_for(b),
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

        def _send_json(self, payload: object, status: int = HTTPStatus.OK) -> None:
            raw = json.dumps(payload).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _send_bytes(
            self,
            data: bytes,
            content_type: str,
            status: int = HTTPStatus.OK,
            head_only: bool = False,
        ) -> None:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Accept-Ranges", "bytes")
            self.end_headers()
            if not head_only:
                self.wfile.write(data)

        def _read_json(self) -> dict:
            length = int(self.headers.get("Content-Length", "0") or "0")
            if length <= 0:
                return {}
            body = self.rfile.read(length)
            try:
                return json.loads(body.decode("utf-8"))
            except Exception:
                return {}

        def _serve_audio_with_range(self, head_only: bool = False) -> None:
            total = len(WAV_BYTES)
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
                    chunk = WAV_BYTES[start : end + 1]
                    self.send_response(HTTPStatus.PARTIAL_CONTENT)
                    self.send_header("Content-Type", "audio/wav")
                    self.send_header("Accept-Ranges", "bytes")
                    self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
                    self.send_header("Content-Length", str(len(chunk)))
                    self.end_headers()
                    if not head_only:
                        self.wfile.write(chunk)
                    return
                self.send_response(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                self.send_header("Content-Range", f"bytes */{total}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self._send_bytes(WAV_BYTES, "audio/wav", HTTPStatus.OK, head_only=head_only)

        def do_HEAD(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path.rstrip("/") or "/"
            if re.match(r"^/api/items/([^/]+)/file/([^/]+)$", path):
                self._serve_audio_with_range(head_only=True)
                return
            m = re.match(r"^/api/items/([^/]+)/cover$", path)
            if m:
                cover = COVERS.get(m.group(1), COVERS["book-1"])
                self._send_bytes(cover, "image/png", HTTPStatus.OK, head_only=True)
                return
            self.send_response(HTTPStatus.NOT_FOUND)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_GET(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path.rstrip("/") or "/"
            qs = urllib.parse.parse_qs(parsed.query)

            if path == "/healthz":
                self._send_json({"ok": True})
                return

            if path == "/status":
                self._send_json(
                    {
                        "app": "audiobookshelf",
                        "isInit": True,
                        "language": "en-us",
                        "serverVersion": "2.33.1-mock",
                        "authMethods": ["local"],
                        "authFormData": {"authOpenIDButtonText": None},
                    }
                )
                return

            if path == "/api/me":
                with state.lock:
                    me_payload = {
                        "mediaProgress": [dict(v) for v in state.progress.values()],
                        "bookmarks": [dict(b) for b in state.bookmarks],
                    }
                self._send_json(me_payload)
                return

            m = re.match(r"^/api/me/progress/([^/]+)$", path)
            if m:
                item_id = m.group(1)
                with state.lock:
                    raw_entry = state.progress.get(item_id)
                    entry = dict(raw_entry) if raw_entry is not None else None
                if entry is None:
                    self._send_json({"error": "not found"}, HTTPStatus.NOT_FOUND)
                else:
                    self._send_json(entry)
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
                self._send_json({"bookmarks": item_bookmarks})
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
                    }
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}":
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
                                {"id": b["authorId"], "name": b["authorName"]}
                                for b in BOOKS
                            ],
                            "genres": sorted({b["genre"] for b in BOOKS}),
                            "tags": [],
                            "series": [{"id": "series-1", "name": "Midnight Tales"}],
                        },
                    }
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/personalized":
                self._send_json(
                    [
                        {
                            "id": "continue-listening",
                            "labelStringKey": "LabelContinueListening",
                            "entities": [
                                {
                                    "id": BOOKS[0]["id"],
                                    "libraryId": LIBRARY_ID,
                                    "media": {
                                        "id": BOOKS[0]["id"],
                                        "metadata": {
                                            "title": BOOKS[0]["title"],
                                            "subtitle": BOOKS[0]["subtitle"],
                                            "authorName": BOOKS[0]["authorName"],
                                            "author": BOOKS[0]["authorName"],
                                        },
                                    },
                                }
                            ],
                        }
                    ]
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/items":
                items = list(BOOKS)
                desc = qs.get("desc", ["0"])[0] == "1"
                items.sort(key=lambda b: b["title"].lower(), reverse=desc)
                limit = int(qs.get("limit", ["50"])[0] or "50")
                page = int(qs.get("page", ["0"])[0] or "0")
                start = page * limit
                page_items = [
                    book_to_library_item(b) for b in items[start : start + limit]
                ]
                self._send_json(
                    {"results": page_items, "page": page, "total": len(items)}
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/authors":
                self._send_json(
                    {
                        "results": [
                            {
                                "id": b["authorId"],
                                "name": b["authorName"],
                                "numBooks": 1,
                            }
                            for b in BOOKS
                        ],
                        "page": 0,
                        "total": len(BOOKS),
                    }
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/stats":
                self._send_json(
                    {
                        "genresWithCount": [
                            {"genre": "Classic", "count": 1},
                            {"genre": "Fiction", "count": 1},
                        ]
                    }
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/narrators":
                self._send_json(
                    {"narrators": [{"name": "Local Narrator", "numBooks": len(BOOKS)}]}
                )
                return

            if path == f"/api/libraries/{LIBRARY_ID}/playlists":
                self._send_json({"results": []})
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
                self._send_json({"book": matched, "authors": [], "series": []})
                return

            m = re.match(r"^/api/items/([^/]+)/cover$", path)
            if m:
                cover = COVERS.get(m.group(1), COVERS["book-1"])
                self._send_bytes(cover, "image/png", HTTPStatus.OK)
                return

            m = re.match(r"^/api/items/([^/]+)/file/([^/]+)$", path)
            if m:
                self._serve_audio_with_range()
                return

            m = re.match(r"^/api/items/([^/]+)$", path)
            if m:
                book = BOOKS_BY_ID.get(m.group(1))
                if book is None:
                    self._send_json({"error": "not found"}, HTTPStatus.NOT_FOUND)
                else:
                    self._send_json(book_to_detail(book))
                return

            m = re.match(r"^/api/authors/([^/]+)$", path)
            if m:
                aid = m.group(1)
                author_books = [
                    book_to_library_item(b) for b in BOOKS if b["authorId"] == aid
                ]
                self._send_json(
                    {"id": aid, "name": "Author", "libraryItems": author_books}
                )
                return

            m = re.match(r"^/api/authors/([^/]+)/image$", path)
            if m:
                self._send_bytes(COVERS["book-1"], "image/png", HTTPStatus.OK)
                return

            self._send_json({"error": f"unhandled GET {path}"}, HTTPStatus.NOT_FOUND)

        def do_POST(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path.rstrip("/") or "/"
            payload = self._read_json()

            if path == "/__reset":
                state.reset()
                self._send_json({"ok": True})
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
                            "version": "2.33.1-mock",
                            "buildNumber": "1",
                        },
                    }
                )
                return

            if path == "/api/items/batch/get":
                ids = payload.get("libraryItemIds", [])
                items = [
                    book_to_library_item(BOOKS_BY_ID[i])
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
                        item_id, current_time=payload.get("currentTime")
                    )
                self._send_json({})
                return

            if path == "/api/session/local-all":
                sessions = payload.get("sessions", [])
                results = []
                for sess in sessions:
                    sid = str(sess.get("id", "local"))
                    item_id = sess.get("libraryItemId")
                    if item_id and "currentTime" in sess:
                        state.update_progress(
                            item_id, current_time=sess.get("currentTime")
                        )
                    results.append({"id": sid, "success": True})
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
            payload = self._read_json()

            m = re.match(r"^/api/me/progress/([^/]+)$", path)
            if m:
                updated = state.update_progress(
                    m.group(1),
                    current_time=payload.get("currentTime"),
                    is_finished=payload.get("isFinished"),
                )
                self._send_json(updated)
                return

            self._send_json({"error": f"unhandled PATCH {path}"}, HTTPStatus.NOT_FOUND)

        def do_DELETE(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path.rstrip("/") or "/"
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
            body: dict | None = None,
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
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=10&page=0&sort=media.metadata.title&desc=0",
        )
        library_items = json.loads(raw)["results"]
        assert st == 200 and len(library_items) == 4
        num_chapters = {
            item["id"]: item["media"]["numChapters"] for item in library_items
        }
        assert num_chapters == {"book-1": 2, "book-2": 2, "book-3": 6, "book-4": 3}
        st, raw, _ = req("GET", "/api/items/book-1")
        detail = json.loads(raw)
        assert (
            st == 200
            and len(detail["media"]["chapters"]) == 2
            and detail["media"]["chapters"][1]["end"] == 300.0
        )
        st, raw, _ = req("GET", "/api/items/book-2")
        book2_detail = json.loads(raw)
        assert (
            st == 200
            and book2_detail["media"]["chapters"] == detail["media"]["chapters"]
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
        assert st == 200 and abs(json.loads(raw)["currentTime"] - 12.5) < 1e-6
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
        st, raw, _ = req("GET", "/api/me")
        assert st == 200 and json.loads(raw)["bookmarks"] == []
        st, raw, _ = req("GET", "/api/me/bookmarks/book-1")
        assert st == 200 and json.loads(raw)["bookmarks"] == []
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
