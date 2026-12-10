# WeChat token native runtime

These 10 unmodified ARM64 libraries are tracked with the application so building
Suzu does not require keeping or downloading the complete WeType APK.
Gradle uses the standard `src/main/jniLibs/arm64-v8a` source directory.

Source: WeType Android 4.0.2, local `base.apk` SHA-256:
`1A8A1F01A50A99C3C4140634E057855B655F0A8F896A071E6487F979E15093BB`.
Only the runtime libraries are included, not the APK, account data, certificates,
tokens, keyboard assets or dictionaries. Per-library digests are in `SHA256SUMS`.

These are third-party binaries, not original Suzu source code. Inclusion in this
repository does not relicense them under Suzu's GPL-3.0 license or establish a
right to redistribute them. Tencent/WeType components and their bundled
third-party dependencies retain their respective owners' rights and applicable
licenses; assess the relevant licenses and distribution permissions before
redistributing a repository copy or APK. Complete upstream licensing material
has not been verified here. No claim of Tencent authorization is made.

The JNI bridge is handwritten application integration code in
`src/main/java/com/tencent/`; native binaries are byte-identical to the tested
runtime. They are not modified to bypass package/signature checks.
