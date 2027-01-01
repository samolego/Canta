---
title: Canta - Installation
description: Installation instructions for Canta.
---
# Installation

1. Install [Shizuku](https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api) from Google Play Store
  - Note: if you're using Android 16 and above, please use [forked version](https://github.com/thedjchi/Shizuku)
2. [Activate Shizuku](https://shizuku.rikka.app/guide/setup/)
3. Install Canta from your preferred source:
   - [F-Droid](https://f-droid.org/en/packages/io.github.samolego.canta/)
   - [IzzyOnDroid](https://apt.izzysoft.de/fdroid/index/apk/io.github.samolego.canta)
   - [GitHub Releases](https://github.com/samolego/Canta/releases/latest/)
   - [Google Play Store](https://play.google.com/store/apps/details?id=io.github.samolego.canta)

## Rooted devices

Shizuku is optional if your device is rooted:

1. Install Canta from any of the sources above
2. Allow root for Canta in the app of your root manager (Magisk, KernelSU, APatch ...)
3. In Canta, select an app and click the trash button
4. Choose **Use root instead** in the dialog about Shizuku

Magisk before version 31.1 asks when Canta first uses root, so you can skip step 2 there.

Canta remembers the choice. To go back to Shizuku, turn off **Use root** in Canta's settings.
Canta also works with [Sui](https://github.com/RikkaApps/Sui), a root module that replaces Shizuku.

::: info
Root doesn't change what Canta does: apps are still uninstalled for the current user only and can be reinstalled.
:::

> For a more detailed Shizuku setup guide, check the [Android Police tutorial](https://www.androidpolice.com/how-to-use-shizuku-for-adb-rootless-mods-on-any-android-device/)
