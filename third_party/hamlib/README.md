# Hamlib integration baseline

Pinned upstream: Hamlib **4.7.2**, commit `40f63488fe0bd751b147f48d62fd217bf53713a0`.
License: LGPL-2.1-or-later. Upstream: https://github.com/Hamlib/Hamlib

Android builds use NDK `30.0.16248370`, API 28 and `--without-libusb`.
The build scripts support ARM64, ARMv7, x86 and x86_64. They check ELF alignment,
normalize the SONAME to `libhamlib.so`, and stage the generated libraries under
`build/generated/hamlibJniLibs/<abi>/`. [Build instructions](../../docs/BUILDING.md)

The Hamlib CI workflow generates a corresponding source archive from the pin.
[Archive script](../../.github/scripts/package_hamlib_source.sh) · [LGPL text](COPYING.LIB)

The USB Radio backend owns Android USB Host access and exposes the CAT serial
connection to Hamlib through a local loopback bridge. The IC-705 WLAN backend
uses its own transport.
