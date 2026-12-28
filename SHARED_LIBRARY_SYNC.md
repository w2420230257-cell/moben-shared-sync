# Moben / iOS shared library test port

Compatible with the earlier `LegadoSharedSyncV1` protocol: per-device manifest, Lamport stamps, foreign field preservation, tombstones, SHA-256 TXT/EPUB blobs. Disabled by default; same WebDAV server/account. Existing original APKs remain installed. Native per-book reading progress sync remains available.

This is an experimental port: backup first and test with a separate sample library. Moben's private-library lock has no equivalent in the partner app; sync fails closed if private books/groups exist. Reading record totals and available daily totals can be exchanged; native sessions/advanced statistics and highlight styles cannot be represented losslessly. Bookmarks/notes and text anchors use portable identities. Imported local books are stored in app-private storage. Device settings stay independent. No credentials are included in source. Never install over a production build until interoperability is verified.
