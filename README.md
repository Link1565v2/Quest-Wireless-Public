# Quest Wireless

Turns wireless debugging (adb over Wi-Fi) back on after your Meta Quest restarts, at the usual port, 5555. After the
first setup you don't need a PC or a cable. No root needed.

**You still press one button.** After each restart the headset asks whether to allow wireless debugging on your network.
Choose **Allow**, and the app does the rest. The Quest forgets this answer whenever it restarts, even if you tick
"Always allow".

Tested on one Quest 2 with Android 14. Other headsets may behave differently.

## Set it up

You need a PC with `adb` (see below), a USB cable, and developer mode on the headset.

### Install adb on your PC

**Windows:** open PowerShell and run:

```
winget install Google.PlatformTools
```

Or download [SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools) from Google, unzip it, open
a terminal in that folder, and type `.\adb` wherever this page says `adb`.

**Linux:** use your package manager:

```
sudo apt install adb              # Ubuntu, Debian
sudo dnf install android-tools    # Fedora
sudo pacman -S android-tools      # Arch
```

Then open a new terminal, plug the headset in, and run `adb devices`. If the headset asks whether to allow USB debugging,
choose **Allow**. The headset should then be listed as `device`.

### Install the app

1. Download the APK file from [Releases](https://github.com/Link1565v2/Quest-Wireless-Public/releases/latest). You can
   skip building it yourself.
2. Connect the headset by USB, then install the app, give it its permission, and open port 5555. Replace
   `path/to/app.apk` with where you saved the file:
   ```
   adb install "path/to/app.apk"
   adb shell pm grant local.questwireless android.permission.WRITE_SECURE_SETTINGS
   adb tcpip 5555
   ```
3. In the headset, open **Quest Wireless** and press **Use the Wi-Fi I'm on now**. Android asks about a key and then
   about your network. For each, tick the "always" box and choose **Allow**.
4. Switch on **Turn on after restart**.

The app shows the address to use on your PC: `adb connect <address>:5555`.

## Is it safe?

- While it's on, any device on your Wi-Fi can ask to connect. The headset asks you before it lets a new computer in, and
  a computer you allow can control nearly everything on it.
- Port 5555 isn't encrypted. Use this only on a network you trust.
- The app turns debugging on only on the Wi-Fi you chose, and is meant to close the port if the headset joins another.
  Press **Turn off** before you take the headset somewhere you don't trust.
- The app connects only to the headset itself, never to the internet.

## If it doesn't work

- **You missed the question or chose Cancel:** open the app and press **Turn on**.
- **You changed your router or Wi-Fi:** press **Change to the Wi-Fi I'm on now**.
- **The app says Android doesn't know its key:** connect by USB, run `adb tcpip 5555`, and do steps 3 and 4 again.

## Remove it

Uninstall it like any other app. The port closes the next time the headset restarts.

## Build it yourself

Only needed if you don't use the download. You need JDK 17 or newer and Android SDK 34.

```
gradlew :app:assembleDebug
```

The file ends up in `app/build/outputs/apk/debug/app-debug.apk`. A version you build yourself can't be installed over the
download, or the other way round: uninstall the old one first.

## How it works

Android lets an app with the right permission switch wireless debugging on, but picks a different port each time. The app
switches it on, connects to it from inside the headset with its own approved key, asks adb to use port 5555, and
switches Android's own setting off again.

## No warranty

Quest Wireless is provided **as is, with no warranty of any kind**, and you use it **at your own risk**. It changes your
headset's debugging settings and opens a way to control it over your network. The Quest Wireless authors aren't liable
for any loss or damage from using it. The full terms are sections 15 and 16 of the [AGPL-3.0](LICENSE).

## Licence

Quest Wireless is free software under the [AGPL-3.0](LICENSE). Not affiliated with Meta.
