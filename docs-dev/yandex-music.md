# Yandex Music migration (alpha)

Native, source-only connector. Use a personal Music OAuth token or device authorization with a client ID/secret entitled to the Music API. The fork does not distribute third-party OAuth client credentials. Yandex ID authorization alone does not imply Music API access. The API is unofficial.

In Android, connect Yandex Music and the Spotify/YouTube Music web routes, then open the existing bulk Transfer screen. Select all supported library entries and playlists; enable Keep source order. Run once per destination. The initial bulk transfer is additive, not a whole-account replacement. Existing jobs retain their own settings.

Likes, saved albums and followed artists sort newest-first when every timestamp is known; otherwise the service's order is preserved. Playlists preserve their listed order. Target services cannot assign original historical save timestamps. Unmatched items need review. Back up destinations before enabling any removals.

Device authorization follows https://yandex.ru/dev/id/doc/ru/codes/screen-code-oauth. Client credentials are not persisted unless explicitly remembered after successful sign-in, and the token is validated against the account endpoint before storage. Device login is available in the Android and desktop connector pages. Manual token login remains available on the server.

No real-account transfer or build has yet been validated. Do not treat this alpha as a verified replacement for an existing library.

## Desktop (Windows)

The unofficial desktop connector registry now includes Yandex Music. Manual Music OAuth token login works through the existing credential form. Device-code sign-in is available in the desktop connector page. Build locally with JDK 21 and Git: `powershell -ExecutionPolicy Bypass -File scripts/build-desktop-windows.ps1`. The script builds the portable native application with the same Gradle and jpackage setup as the upstream Desktop workflow; no WiX/MSI or Android SDK is needed. It refuses to overwrite a dirty worktree. Use `-SkipTests` only for development.

Yandex mirror jobs require explicit review for any removal, not only large removals. Unmatched/uncertain/ignored source entries block removal; both lists are freshly re-read and backed up before writes, failed additions block removal. This is per-list mirroring, not a global account wipe. Extra destination playlists are not deleted by a mirror job. Real-account and Windows tests are still required.

The desktop home page offers **Yandex migration** after connecting Yandex. Choose a Spotify or YouTube Music web account, read the libraries, select sections and optionally map playlists to existing destinations. Preparing creates manual ordered syncs only. Use the batch review screen to preview and run the selected jobs sequentially. No unrelated playlists are removed by migration itself.

Desktop device sign-in keeps client credentials only in a short-lived in-memory session. The migration page can export both complete listed libraries to local JSON (migration-backups under the data folder), and requires a successful snapshot before preparing mirror jobs. An explicit post-migration cleanup review is available for eligible extra playlists. Real provider response completeness and restoration are not yet verified.

## Desktop playlist cleanup

After all library sections have been successfully mirrored, open **Review extra destination playlists**. The cleanup checks reports and fresh matching plans, protects all playlists referenced by any sync, and lists only eligible unmapped playlists. Select the exact playlists and type DELETE. Approval expires in 15 minutes. Both libraries must still match the review; a fresh local JSON backup is written before any removal. Each removal is verified before the next one starts. Spotify removes selected regular playlist IDs from its library. YouTube Music deletes only playlists with a positively detected editable header; saved playlists without verified ownership remain untouched. Empty or unsupported source sections and incomplete reads can block cleanup. This conservative workflow has not been compiled or tested on a real account. JSON restore and dislikes are not implemented.

## Both platforms

Desktop has a dedicated Migration navigation tab, account status cards, stage indicator, searchable library selection and explicit add/replace choice. Android Transfer now has a search box, selection count and defaults to preparing rather than immediately running Yandex jobs. Android uses the shared provider and engine; the desktop batch review, backup and cleanup wizard are not yet ported to Android.

Build Desktop with `scripts/build-desktop-windows.ps1`. Build the full Android debug APK on Windows with `scripts/build-android-windows.ps1` (Android SDK 36 and JDK required; optional `-Install` for one connected device). Neither build script updates an existing checkout; pull the branch explicitly. Both builds remain unverified here.

Android now offers a dedicated read-only batch preview for new Yandex-to-Spotify-web or Yandex-to-YTM transfers, using the same library snapshot reader as Desktop. Both libraries are saved as JSON in app-private storage before enabling the additive run, with optional export through the Android document picker. The screen skips existing routes, displays unresolved matches and allows up to 150 new jobs per run to stay below WorkManager input limits. Android destructive replacement and cleanup are not yet exposed in this wizard. Preview results are recalculated by the worker. Both platform builds and live provider behavior remain unverified.

## Recovery

Desktop Migration > Restore from backup and Android Transfer > Restore list private local JSON migration backups. The destination library from a snapshot can be restored into a connected account of the same service (Spotify web or YTM). The preview reports additions and new copies; applying adds only missing library IDs, creates private copies of playlists, checks native identifiers and verifies results. No deletions or original historical timestamps are restored. Saved playlists become copies; covers and exact original ownership are not restored. A failed operation can leave partial additions or newly created copies: inspect before retrying. External JSON import is not implemented yet. Builds and real-account recovery remain unverified.

## Device-code sign-in

Like yamusic-rs, the normal flow uses a short user code on ya.ru/device and polls for authorization. Set YANDEX_MUSIC_CLIENT_ID and YANDEX_MUSIC_CLIENT_SECRET to your own authorized native-client credentials in the Desktop launch environment and before building the APK. The APK includes its configured client credentials, so do not supply a confidential server secret. No other application's credentials are reused. Without configuration, advanced manual token/client entry remains available. Music access must be accepted by Yandex; the flow requests music:content and music:read, not write. Not yet tested against live OAuth.

### Reuse authorized device client

The previous read-only Music API connector remains the source. Device code authorization uses the distributor's own configured client, or a user-supplied authorized client remembered locally after a successful Music API validation (opt-in, not committed to Git). A remembered client survives account sign-out; advanced sign-in options provide a forget action. It uses the existing platform token vault and may be included in encrypted full sign-in backups. A build with no authorized client still requires initial configuration; this change does not grant Music API access to an ordinary Yandex ID application. No archive export is required for the API path. Live authorization and builds are unverified.

### Browser sign-in (no device code)

The default browser path follows the publicly documented implicit OAuth flow at https://ym.marshal.dev/token/#implicit-oauth using the public client identifier (no client secret). Android uses a dedicated WebView; native Desktop uses a separate SWT browser window. Only Yandex HTTPS navigation is allowed and the authorization return must contain the requested state. The existing read-only Music API validates the returned token before saving. This is unofficial and may be refused or changed by Yandex; native return interception and live authorization have not been verified. Desktop external browser fallback accepts the full return URL or an existing token. Never share the return URL. Device-code configuration is still available under advanced options.
