# Security

Report a vulnerability to c.saravanapriyan@gmail.com rather than in a public issue, and give a reasonable
time to fix it before disclosing.

The sandbox is not a security boundary against a malicious image or a kernel bug: there is no seccomp or
AppArmor profile and no read-only root filesystem ([docs/known-issues.md](docs/known-issues.md)). Reports
about a sandbox escape, an auth bypass, the `git_push` allowlist or a tool reaching outside `/workspace` are
still welcome, because those are the boundaries the code does claim.
