The web terminal serves unmodified `xterm.js` browser assets directly from `espressh.jar` at runtime, so runtime execution is completely offline and requires no npm installation or network access.

In keeping with the third-party hygiene policy, these files are **not committed to Git**. During Maven build (`generate-resources` phase of `espressh-runtime`), `maven-antrun-plugin` downloads any missing files into `${settings.localRepository}/espressh/web/`, verifies every file's SHA-256 checksum, and packages them into `META-INF/espressh/web/vendor/` inside `espressh.jar`. For offline builds, pre-populate that cache or pass `-Dxterm.assets.dir=/path/to/vendor`. Setting this property skips browser asset downloads even when Maven is online. The directory must contain all four files below. A missing file or incorrect checksum fails the build.

| File | Upstream | SHA-256 |
| --- | --- | --- |
| xterm.js | [@xterm/xterm 5.5.0](https://cdn.jsdelivr.net/npm/@xterm/xterm@5.5.0/lib/xterm.js) | `1f991ac3b4b283ebf96e60ae23a00a52765dd3a2e46fa6fdda9f1aab032f7495` |
| xterm.css | [@xterm/xterm 5.5.0](https://cdn.jsdelivr.net/npm/@xterm/xterm@5.5.0/css/xterm.css) | `ba8e6985669488981ccf40c0cefe3aba80722cb6c92de7ad628b0bd717faf2b6` |
| addon-fit.js | [@xterm/addon-fit 0.10.0](https://cdn.jsdelivr.net/npm/@xterm/addon-fit@0.10.0/lib/addon-fit.js) | `bdaefa370b1bfc42ee88d46fe6072400902a4d4b2d45cd93438dda9b23c97089` |
| XTERM-LICENSE | [MIT](https://cdn.jsdelivr.net/npm/@xterm/xterm@5.5.0/LICENSE) | `b569f629d00f2626a8100df2a1798210535621e42164dfd426a6fe5aac7b0ccd` |
