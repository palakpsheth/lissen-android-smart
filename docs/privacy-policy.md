# Lissen Smart Privacy Policy

_Last updated: 2026-12-14_

Lissen Smart is an open-source Audiobookshelf client for Android, published by Palak Sheth ("the developer"). This policy explains what the app does with your data.

## Summary

- No analytics, no crash reporting, no advertising, no tracking SDKs.
- The developer operates no backend and receives none of your data.
- The app talks only to the Audiobookshelf server you configure.

## Data stored on your device

- The server URL and the credentials or session token you enter.
- Library metadata and covers cached from your server.
- Audiobooks you download for offline listening.
- Settings and playback state.
- Smart Sleep learning data and local telemetry. This stays in the app's private storage (`noBackupFilesDir`), is excluded from Android backup and is never transmitted.

## Data sent off your device

Only to the server you enter:

- login credentials or tokens when you sign in,
- library and playback requests,
- playback progress and listening sessions (the same synchronization Audiobookshelf performs),
- downloads.

The developer never receives this data. The server is run by you or by whoever administers it, and that operator's policies govern the data on it.

## Permissions

- Notifications: playback controls.
- Local network: connect to a server on your LAN.
- Location and physical activity (optional, requested only from Smart Sleep settings): used on-device to detect travel or steps while you fall asleep. Never transmitted. You can deny them and still use playback.

The app does not request microphone, contacts, camera, SMS or background location access.

## Third parties

No ad networks, analytics providers or crash reporters are included. Google Play itself processes data as part of installing and updating the app, under Google's own policies.

## Children

The app is not directed to children under 13.

## Retention and deletion

Local data is deleted when you uninstall the app or clear its storage. Data on your Audiobookshelf server is managed by you or by the server's administrator.

## Open source

Lissen Smart is a fork of Lissen by Max Grakov (MIT License). Source and releases: https://github.com/palakpsheth/lissen-android-smart

## Changes and contact

Any changes to this policy are published at this URL. Questions: https://github.com/palakpsheth
