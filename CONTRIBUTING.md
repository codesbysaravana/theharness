# Contributing

Branch from `main`, one change per pull request, and write commit messages as `type(scope): summary`.

Before opening one, run `mvn -B test` and `cd web && npm test`. CI also runs `mvn -B -Pdocker-it verify`
and the auth module's Gradle tests, so a green `mvn test` on its own is not the whole gate.

Say what changed and why in the pull request. If a change moves a number the README quotes, re-measure it
and update the conditions beside it, not just the number.
