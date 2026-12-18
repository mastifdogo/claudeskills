# Hey Claude (Android)

A small Android app that listens for **"Hey Claude"** and opens the Claude app,
so you can start a voice chat without touching the phone, earbuds in.

- The listening is done on the phone by [Vosk](https://alphacephei.com/vosk/) with
  a small English model; no audio leaves the phone.
- When it hears the phrase it lets go of the microphone, wakes the screen and
  opens Claude (its voice assistant if Claude answers to one, otherwise the app).
- To open Claude it tries, in order: a screen picked by hand, Claude's own
  assistant screens (voice assist, voice command, hands-free search, assist),
  the same requests sent to the default assistant when that is Claude, and last
  a plain launch, which only shows Claude's home screen.
- **Check what Claude can open** in the app shows which of those reach Claude
  and lists every screen the Claude app lets other apps open. Tap one to try it,
  long-press it to have the wake word open that one; **Copy this list** copies
  the report to paste into a chat.
- It starts listening again once no app has used the microphone for about
  10 seconds, which is when Claude's voice chat has ended. "Listen now" in its
  notification starts it again straight away.
- It can listen through the earbuds' microphone (a setting). That holds the
  earbuds in headset mode the whole time, so music sounds like a phone call.

## Install

Every push that changes this folder builds an APK in GitHub Actions and posts it
as a release named `Hey Claude 0.1.N`. Open the release on the phone, download
the APK and install it (Android asks to allow installs from the browser once).

Then in the app: allow the microphone, allow opening over other apps, let it run
in the background, and tap **Start listening**. For a locked phone, add the
earbuds as a trusted device under Smart Lock so the phone stays unlocked while
they're connected; Android won't open another app over the lock screen.

## Updates

The app updates itself: when you open it, it checks the releases here, and if a
newer one is out the button under **Updates** says **Install Hey Claude 0.1.N**.
The first time, Android asks you to let Hey Claude install apps.

Builds are signed with `app/debug.keystore`, kept in the repository so every
build has the same key and can install over the last one. Builds from before
0.1.4 used a new key each time, so uninstall those once and install by hand.
To sign with a private key instead, set these repository secrets (that changes
the key, so it means one more uninstall): `HEYCLAUDE_KEYSTORE_BASE64` (the
keystore, base64), `HEYCLAUDE_KEYSTORE_PASSWORD`, `HEYCLAUDE_KEY_ALIAS`,
`HEYCLAUDE_KEY_PASSWORD`.
