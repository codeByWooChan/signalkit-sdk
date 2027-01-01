# Publishing to Maven Central

For maintainers. Releases are built and uploaded by GitHub Actions (`.github/workflows/publish.yml`); no local signing key or Maven Central credential is needed. Uploads use the [Central Publisher Portal API](https://central.sonatype.org/publish/publish-portal-api/) with `USER_MANAGED` publishing: the workflow uploads and waits for validation, and a maintainer presses **Publish** in the Portal.

## What gets published
Group `io.github.codebywoochan`, one version for all six artifacts:

| Artifact | Packaging | Javadoc |
|---|---|---|
| `signalkit-core`, `signalkit-rules` | jar | Dokka (javadoc layout) |
| `signalkit-collector`, `signalkit-storage`, `signalkit`, `signalkit-testing` | aar (release variant) | AGP `withJavadocJar()` (Dokka-based) |

Each artifact ships the main file, `-sources.jar`, `-javadoc.jar`, POM and Gradle module metadata, with `.md5`/`.sha1`/`.sha256`/`.sha512` checksums and, for uploads, `.asc` signatures. `samples` and `integration-tests` are never published.

## Local checks (no credentials)
```bash
./gradlew verifyCentralPublication   # stage into build/central/repository and check it
./gradlew centralBundle              # also zip it: build/central/signalkit-<version>-bundle.zip
```
`verifyCentralPublication` checks coordinates, versions (no SNAPSHOT), required POM fields, checksums, sources and javadoc jars, release variants, module metadata, inter-module versions, and that no tests, samples, local paths, e-mail addresses or key material ended up in the artifacts. The report is in `build/central/verification.txt`. A local run is unsigned and is not a complete check: signatures and the Portal's own validation happen only in the workflow.

## One-time setup
1. **Central Portal account and namespace.** Sign in at [central.sonatype.com](https://central.sonatype.com) and verify the `io.github.codebywoochan` namespace (GitHub namespaces are verified automatically when you sign in with GitHub, or through a temporary public repository named after the verification key).
2. **User token.** Portal → account → *Generate User Token*. This is a username/password pair, not your login password.
3. **Signing key.** A PGP key used only for this project, with its public key published on `keyserver.ubuntu.com` or `keys.openpgp.org`.
4. **GitHub environment.** Repository Settings → Environments → `maven-central`: restrict deployments to the `main` branch and, if you like, require a reviewer. Add these environment secrets (not repository secrets):

| Secret | Value |
|---|---|
| `MAVEN_CENTRAL_USERNAME` | user token username |
| `MAVEN_CENTRAL_PASSWORD` | user token password |
| `SIGNING_KEY` | ASCII-armored private key, including the `-----BEGIN PGP PRIVATE KEY BLOCK-----` lines |
| `SIGNING_PASSWORD` | passphrase of that key |

Only the `upload` job uses this environment. Dry runs, pull requests and the regular CI never see these secrets. If the key has a separate signing subkey, export that subkey as `SIGNING_KEY`.

## Releasing a version
1. Set `version` in `gradle.properties`, update `CHANGELOG.md`, merge to `main` and wait for CI.
2. Tag that commit `v<version>` and create the GitHub release.
3. Actions → **Publish to Maven Central** → *Run workflow* on `main` with `release_version` and `mode: dry-run`. This runs the tests, lint, ABI check, integration tests and the pre-flight check. Nothing is signed or uploaded.
4. Run it again with `mode: upload` and the version repeated in `confirm`. The workflow signs, uploads and waits until the deployment is `VALIDATED`, then prints the deployment ID.
5. Open [Deployments](https://central.sonatype.com/publishing/deployments), check the files and press **Publish**. Uploaded is not published until you do. Publishing to Maven Central can take a while after the Portal shows `PUBLISHED`.

### Publishing from a commit after the tag
The workflow always builds `main`. If `main` is ahead of the release tag, it only proceeds when:
- every changed file since the tag is publishing infrastructure or documentation (`.github/`, `docs/`, top-level `*.md`, `context7.json`, the root and module `build.gradle.kts`, `gradle/libs.versions.toml`, `gradle/central-publishing.gradle.kts`), and
- a build of the tag and a build of `main` produce identical SDK content: every class file, resource and manifest in the JAR/AAR, the sources, and the POM and module dependencies (`.github/scripts/release_fingerprint.py`).

Any other difference stops the run. Release a new version instead.

## When something fails
- **Dry run fails:** fix it on `main`; nothing was uploaded.
- **`FAILED` in the Portal:** the workflow prints the Portal's errors. Fix the cause and upload again; drop the failed deployment in the Portal afterwards if you no longer need it.
- **Timeout while `PENDING`/`VALIDATING`:** check the deployment ID in the Portal before uploading again.
- **Already on Maven Central:** the workflow refuses to run. Published versions cannot be changed, replaced or deleted; release a new version.
