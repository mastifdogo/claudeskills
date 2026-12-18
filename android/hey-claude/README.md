# Hey Claude (Android)

A small Android app that listens for **"Hey Claude"** and opens the Claude app,
so you can start a voice chat without touching the phone, earbuds in.

- The listening is done on the phone by [Vosk](https://alphacephei.com/vosk/) with
  a small English model; no audio leaves the phone.
- When it hears the phrase it lets go of the microphone, wakes the screen and
  opens Claude (its voice assistant if Claude answers to one, otherwise the app).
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

Builds are signed with a throwaway key unless these repository secrets are set,
so until then uninstall the old version before installing a new one:
`HEYCLAUDE_KEYSTORE_BASE64` (the keystore, base64), `HEYCLAUDE_KEYSTORE_PASSWORD`,
`HEYCLAUDE_KEY_ALIAS`, `HEYCLAUDE_KEY_PASSWORD`.
