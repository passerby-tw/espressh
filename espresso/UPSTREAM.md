# Espresso source and build

The source under `espresso/` was imported from
[oracle/graal](https://github.com/oracle/graal) at tag `vm-25.5.5.0.3`,
commit `e3cb74fceaf6ee4f50366d5ab2bbf602e464475d`.

Espressh also imports [Graal PR #15200](https://github.com/oracle/graal/pull/15200),
merged upstream as `d18ed1878abb4336cb0bdcfd05265fb1216e753e`. It changes
Espresso's dense quick-node array to grow geometrically with a per-method
capacity bound.

[Graal PR #15199](https://github.com/oracle/graal/pull/15199), merged upstream as
`f990db37abc8547859bd467cef72f33cca8de963`, gives system modules precedence
over extension modules in the composed finder.

The [Espresso JVM license](espresso/LICENSE) is GPL version 2. Individual
source files and bundled components carry their own license notices.
Espressh-authored code is licensed under the repository-level MIT license.
The combined runtime distribution is licensed under GPL-2.0-only. See the
[repository licensing section](../README.md#license) for distribution scope.

The Maven reactor builds the Espresso annotation processor and the JVM with
its EspressoLibs implementation. The runtime supplies its own extensions
through service providers. Truffle, Polyglot, Espresso shared code and the
published EspressoLibs resources remain version-matched Maven dependencies.
