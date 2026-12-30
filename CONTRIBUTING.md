# Contributing

Bug reports, captures from other DSM versions and patches are welcome.

- Read [`README.md`](README.md) for what the library does, [`docs/plan.md`](docs/plan.md) for what comes next,
  and the "Rules" of [`CLAUDE.md`](CLAUDE.md), which apply to people too. Open an issue before a large change.
- Never include a password, a session id, a device token or the address of a NAS, in code, fixtures or issues.
  [`tools/capture`](tools/capture/README.md) anonymizes responses; read its output before sharing it.
- Write your own code. Do not copy from other clients, and never from Synology's software or documentation.
- Start each source file with the two SPDX lines, as the others do (`tools/check-spdx.sh`).
- `cargo fmt`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace` and
  `cargo deny check` must pass.

## Licence of contributions

By submitting a contribution, you confirm that you have the right to submit it, and you agree that:

1. it is licensed under the GNU Lesser General Public License, version 3 or later, like the project;
2. the author of dsm-client, [anderewrey](https://github.com/anderewrey), may also license it under other terms, as part of dsm-client.

You keep the copyright of your contribution. The second point lets the author grant exceptions, for example to an
app that cannot meet the LGPL on iOS, without asking every contributor each time.
