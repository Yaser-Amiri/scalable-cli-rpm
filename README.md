# Scalable CLI RPM

This project packages [Scalable CLI](https://github.com/ScalableCapital/scalable-cli) as an x86_64 RPM for openSUSE and Fedora. It installs the upstream Linux executable as `/usr/bin/sc` without rebuilding it from source and includes the upstream and third-party licenses and notices. This package is not maintained or endorsed by Scalable Capital.

## How it works

The Babashka updater checks GitHub for the latest stable release and skips it if the [openSUSE Build Service (OBS)](https://build.opensuse.org/) already has that version or a newer one. For a new release, it verifies the upstream archive against the signed checksums and compares the license files and dependency data with `license-baseline.edn`. If the baseline is approved and the inputs match, it generates the RPM spec and submits the sources to OBS, which builds the RPM. Otherwise it stops for review.

A GitHub Actions workflow runs the updater on a schedule and can also be started manually. It submits to package `scalable-cli` in OBS project `home:Yaser_Amiri:scalable-cli`.

## Local commands

- `bb check` shows the latest stable upstream release.
- `bb license-review` verifies the archive and writes the review files and an unapproved candidate baseline to a temporary directory.
- `bb dry-run` prepares RPM sources locally without contacting OBS. It requires an approved, matching baseline.
- `bb publish` can submit sources to OBS. It requires `osc` and OBS credentials.

Run these commands from the repository root with Babashka installed. The commands that verify the archive also need Minisign. A baseline with `:license-expression nil` is not approved.

The upstream executable bundles the D-Bus C library, but the upstream notices omit its license, so this repository supplies it as `COPYING-dbus`. When `libdbus-sys` changes in `Cargo.lock`, compare that file with `vendor/dbus/COPYING` in the new crate before approving the baseline.
