# Yandex Music migration (alpha)

Native, source-only connector. Use a personal Music OAuth token or device authorization with a client ID/secret entitled to the Music API. The fork does not distribute third-party OAuth client credentials. Yandex ID authorization alone does not imply Music API access. The API is unofficial.

In Android, connect Yandex Music and the Spotify/YouTube Music web routes, then open the existing bulk Transfer screen. Select all supported library entries and playlists; enable Keep source order. Run once per destination. The initial bulk transfer is additive, not a whole-account replacement. Existing jobs retain their own settings.

Likes, saved albums and followed artists sort newest-first when every timestamp is known; otherwise the service's order is preserved. Playlists preserve their listed order. Target services cannot assign original historical save timestamps. Unmatched items need review. Back up destinations before enabling any removals.

Device authorization follows https://yandex.ru/dev/id/doc/ru/codes/screen-code-oauth. Client credentials are not persisted, and the token is validated against the account endpoint before storage. Device login is available in the Android and desktop connector pages. Manual token login remains available on the server.

No real-account transfer or build has yet been validated. Do not treat this alpha as a verified replacement for an existing library.

## Desktop (Windows)

The unofficial desktop connector registry now includes Yandex Music. Manual Music OAuth token login works through the existing credential form. Device-code sign-in is available in the desktop connector page. Build locally with JDK 21 and Git: `powershell -ExecutionPolicy Bypass -File scripts/build-desktop-windows.ps1`. The script builds the portable native application with the same Gradle and jpackage setup as the upstream Desktop workflow; no WiX/MSI or Android SDK is needed. It refuses to overwrite a dirty worktree. Use `-SkipTests` only for development.

Yandex mirror jobs require explicit review for any removal, not only large removals. Unmatched/uncertain/ignored source entries block removal; both lists are freshly re-read and backed up before writes, failed additions block removal. This is per-list mirroring, not a global account wipe. Existing unmatched destination playlists are not deleted. Real-account and Windows tests are still required.

The desktop home page offers **Yandex migration** after connecting Yandex. Choose a Spotify or YouTube Music web account, read the libraries, select sections and optionally map playlists to existing destinations. Preparing creates manual ordered syncs only. Preview them individually before running. No unrelated playlists are removed.

Desktop device sign-in keeps client credentials only in a short-lived in-memory session. The migration page can export both complete listed libraries to local JSON (migration-backups under the data folder), and requires a successful snapshot before preparing mirror jobs. No automatic global playlist deletion is implemented. Real provider response completeness and restoration are not yet verified.
