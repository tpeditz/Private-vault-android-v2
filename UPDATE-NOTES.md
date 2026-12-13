# Private Vault update candidate

This source package is based on 2.1.1 (39f6134). The Android version remains 2.1.1, code 7. Choose a higher version code and the next version name before signing a public update. Keep the existing application ID and signing key for upgrades.

## What changed

* **Selection** — Long-press a row or tap the selection icon. Tap rows to toggle them. Select all applies to the visible results. Close or Back exits. The top bar replaces the title and hides unrelated actions. The Add button is in the toolbar on Notes, Passwords and Media.
* **Logins** — The bottom tab is labeled Logins. Password tools and CSV import are in the three-dot menu. Tap Copy in the list or editor. Generating over a nonempty password asks first and masks the result. Selecting an older password loads a draft that still needs saving.
* **Recovery** — Open Trash in Passwords or Notes. Tap Restore for one item, or select several and tap the restore icon. To restore all matches, use Select all first. Archived items return to Archived. Permanent deletion from Trash asks first. Files, albums and links have confirmation dialogs and do not use the password Trash.
* **Editing** — Passwords and links ask about unsaved edits and stay open on a failed save. Notes and passwords have archive controls. Search clears when switching tabs and includes checklist entries.
* **CSV** — Named folders are matched or created. Identical rows are skipped. Different notes or folders are preserved. Use an unambiguous password header such as password or login_password. Previously skipped rows require reimport. Existing records are not automatically reorganized.
* **Media** — Create an album in Albums. Select photos or videos, then choose More actions and Move to album. A file belongs to one album. Removing the album keeps the files.
* **Status** — Home counts user content. The dashboard separates confirmed full and partial local backup dates. Older exports have unknown scope. Password health uses the same reuse penalty in both views. Manually changing a scanned authenticator secret resets the displayed settings to 6 digits, 30 seconds and SHA1.
* **Administration** — The audit view filters on the server and requests additional pages. Updated web assets are in docs/admin.

## Before publishing

Use a test vault and disposable data. Verify an upgrade from the previous signed release, unlock, copy, select, restore, backup and recovery on real devices. Check large fonts, compact screens, landscape, dark mode and TalkBack. Confirm that declining a permanent deletion leaves the item intact. Test cloud sign-in and backup separately with a test account. Keep backups of existing vaults before an upgrade.

Run the existing Gradle checks and the new SelectionSmokeTest emulator workflow on GitHub. No signing keys, local SDK, user vault, or release binaries are included here.
