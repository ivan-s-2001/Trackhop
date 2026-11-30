# Yandex Music migration (alpha)

Native, source-only connector. Use a personal Music OAuth token or device authorization with a client ID/secret entitled to the Music API. The fork does not distribute third-party OAuth client credentials. Yandex ID authorization alone does not imply Music API access. The API is unofficial.

In Android, connect Yandex Music and the Spotify/YouTube Music web routes, then open the existing bulk Transfer screen. Select all supported library entries and playlists; enable Keep source order. Run once per destination. The initial bulk transfer is additive, not a whole-account replacement. Existing jobs retain their own settings.

Likes, saved albums and followed artists sort newest-first when every timestamp is known; otherwise the service's order is preserved. Playlists preserve their listed order. Target services cannot assign original historical save timestamps. Unmatched items need review. Back up destinations before enabling any removals.

Device authorization follows https://yandex.ru/dev/id/doc/ru/codes/screen-code-oauth. Client credentials are not persisted, and the token is validated against the account endpoint before storage. Device login is currently Android only. Manual token login remains available on the server.

No real-account transfer or build has yet been validated. Do not treat this alpha as a verified replacement for an existing library.
