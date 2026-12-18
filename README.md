# ScreenGrab

ScreenGrab is one Android app with **Host** and **Client** modes. It connects over a private Tailscale network; Tailscale encrypts traffic between devices. No port forwarding is required, and the host rejects connections from outside Tailscale's IPv4 address range.

## Use

1. Install Tailscale on both Android phones and sign them into the same tailnet.
2. On the home phone, open Tailscale and note its `100.x.x.x` IPv4 address.
3. In ScreenGrab, choose **Host**, enter that address, enable **Tap access**, and tap **Start host**.
4. Approve Android's screen-capture prompt. ScreenGrab displays an 8-digit access code and keeps a foreground notification active while the host is running.
5. On the school phone, choose **Client**, enter the host's Tailscale address and code, and tap **Connect**. Tap the displayed screen to send taps.
6. Each new client connection produces a notification on the host. Use **Disconnect** in that notification or **Stop host** in the app to revoke access immediately. The code expires when the host stops.

Only one client can be connected at a time. Both devices must be online and reachable through Tailscale. The client must be in the same tailnet as the host.

Android may stop the host if battery restrictions terminate the foreground service. The host must be started manually and Android screen-capture permission must be granted for each host session.

## Build

The project is an Android Gradle project. Build a debug APK with:

```sh
gradle assembleDebug
```
