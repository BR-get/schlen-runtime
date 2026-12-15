# winlator-runtime (LGPL-2.1 module)

Console-only Winlator runtime module integrated into Schlen Terminal as a
separate LGPL-2.1 library module.

- Source basis: `BR-get/winlator-app` branch `schlen/main` (Winlator v11.3.0, commit `cf20012`).
- License: GNU LGPL-2.1; see `LICENSE` and `THIRD_PARTY_NOTICES` in the main project.
- Contents: Wine/Box64/glibc RootFS preparation, Wine prefix container management,
  SysV shared-memory bridge and xconnector native support, plus `box64 + wine`
  command launch and interactive PTY console command construction.

This module does not bundle large runtime archives; assets come from
`BR-get/schlen-assets` group `winlator-runtime-st` through ST's AssetStore.
The patched `rootfs-st.tzst` and `box64-0.4.4-st.tzst` have their ELF interpreter
rewritten to `/data/data/top.schlen.terminal/files/rootfs/lib/ld-linux-aarch64.so.1`.
