# Where Aniwa stands (31 Dec 2026)

- Last installable build: commit "Less grain in shadows" (4K, crystal clear, sharp zoom).
- Written but never compiled or tested on a phone: studio lights, light on faces, and the new main look. The photo engine part passes `engine-test/`; the Kotlin part has only been checked for syntax.
- GitHub builds stopped on 31 Dec with a billing message. To build without GitHub: `ci/build_here.sh`.
- Keep signing with `app/test.keystore`, so updates install over the app already on the phone.
- After building: send the arm64 APK to Robert, and say clearly that virtual phone tests were not run.
