# Quest Wireless

Turns wireless debugging (adb over Wi-Fi) back on after your Meta Quest restarts, at the usual port, 5555. After the
first setup you don't need a PC or a cable. No root needed.

**You still press one button.** After each restart the headset asks whether to allow wireless debugging on your network.
Choose **Allow**, and the app does the rest. The Quest forgets this answer whenever it restarts, even if you tick
"Always allow".

Tested on one Quest 2 with Android 14. Other headsets may behave differently.

## Set it up

You need a PC with `adb`, a USB cable, and developer mode on the headset.

1. Get the app's APK file. If you downloaded it, go to step 2. To build it yourself, use JDK 17 or newer and Android SDK
   34. The file ends up in `app/build/outputs/apk/debug/app-debug.apk`.
   ```
   gradlew :app:assembleDebug
   ```
2. Connect the headset by USB, then install the app, give it its permission, and open port 5555. Replace
   `path/to/app.apk` with where your APK file is:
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

## How it works

Android lets an app with the right permission switch wireless debugging on, but picks a different port each time. The app
switches it on, connects to it from inside the headset with its own approved key, asks adb to use port 5555, and
switches Android's own setting off again.

Not affiliated with Meta.
