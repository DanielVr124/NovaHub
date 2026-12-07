# Third-party notices

## Moonlight common-c

NovaLink's native streaming-core integration uses
[moonlight-common-c](https://github.com/moonlight-stream/moonlight-common-c)
at commit `874ac9548f1bd6f095ef2b435c42cdde460e7821`.

- License: GNU General Public License v3.0 (GPL-3.0).
- The upstream license and source are available in the linked repository.
- NovaLink's integration is intended for private, personal use. If a build is
  later distributed to another person, review and satisfy the GPL source and
  notice requirements before sharing it.

## Mbed TLS

The native Moonlight core is configured to use
[Mbed TLS](https://github.com/Mbed-TLS/mbedtls) at tag `v3.6.4).

- License: Apache License 2.0.
- The upstream license is included in the Mbed TLS source fetched at build time.

## Existing ENet experiment

The legacy NovaStream JNI transport currently uses
[zpl-c/enet](https://github.com/zpl-c/enet) at commit
`0f2cd89ece8d2c626d5aaef3a748ea888de388d8`. It remains temporarily in the native build as a compatibility fallback; the
active NovaLink streaming path now uses Moonlight common-c.
