# FuseOS v3 — Android

This repository contains the Android application only. The Windows companion is a separate project and is not included here.

## Uploading to a new GitHub repository

1. Create a new, empty GitHub repository.
2. Extract this ZIP on your computer.
3. Upload the **contents** of the extracted folder to the repository's root. The `.github` folder must also be uploaded.
4. Commit the files to the `main` branch.
5. Open the repository's **Actions** tab. The workflow named **Build FuseOS Android** will run automatically.

Do not upload the ZIP itself, and do not place the project inside an extra nested folder in the repository.

## Build output

The workflow runs unit tests and builds the debug APK using JDK 17 and Gradle 8.11.1. When the workflow succeeds, download `FuseOS-v3-debug-apk` from that workflow run's Artifacts section.

## Project

- Android application ID: `com.fuseos.app`
- Minimum Android version: API 26
- Compile / target SDK: API 35
- Android source and tests: `app/src/`
