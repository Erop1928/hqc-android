# hqc for Android

A native Android app that shows the [hqc](https://github.com/DrZlo13/HQC) web client in a WebView,
as hqc's `macos/` app does on a Mac, with
native parts where a browser tab on a phone falls short:

- **Media panel.** The client's attach button opens a panel the height of the keyboard with a
  camera tile and the phone's recent photos and videos (newest first, a video with its length).
  A tap on a photo's circle picks it, the number shows the order, **Attach N** puts them into the
  input; a tap on the photo itself opens it in the editor. The row under the grid takes a photo
  or a video with the camera (a long press on the camera tile records a video), the clipboard's
  image (when it holds one) or any file from the system picker. The panel asks for the gallery
  once; with access to only some photos (Android 14+), its second cell picks more. A picker that
  wants other types (a skill's `.md`) gets the system picker.
- **Photo editor.** Crop (drag the frame's corners, edges or the frame itself; Reset), a quarter
  turn, a free stroke, an arrow, an oval to circle something, and a text (a tap places it, a tap
  on it edits it, a drag moves it), in seven colours and three widths, with Undo. Done saves the
  result as a new file, picked in the panel and marked with a pencil; the original stays as it
  is. A photo just taken with the camera goes through the editor too.
- **Share → hqc** from any app (gallery, Telegram, a file manager): the files go into the input
  of the open session, or of the next one opened. Shared text goes into the input as text.
- **The keyboard's images.** An image or GIF that Gboard inserts (from its clipboard or its
  stickers) becomes an attachment.
- **Attachments.** Open fetches the file with the page's sign-in and opens it in the app for its
  type (a PDF viewer, the video player); an HTML page opens in the browser. A file the client only
  offers to download (a PDF, a video, an archive) gets an Open of the app's own. Download saves the
  file into Downloads under the name the hub gives it.
- **Quote** in the text selection menu: the selected text of a message goes into the input as a
  quote, as the right-click menu's Quote does on a computer.
- **Notices** over Firebase Cloud Messaging (hqc's SPEC §16, `/api/push/fcm`): a session finished, or
  an agent asks for permission or a question. The app registers its FCM token and a key of its
  own with the hub, which seals each notice with that key (Google carries only ciphertext); the
  app opens it, shows it unless that session is on the screen, and a tap opens the session. The
  hub needs `HQC_FCM_CREDENTIALS_FILE` (hqc's RUNBOOK §1.10).
- **Sign-in** through the hub's native sign-in (hqc's SPEC §6, `/api/native/login`, the hub needs
  `HQC_NATIVE_SIGN_IN=1`): the identity provider's page opens in a Custom Tab, since Google
  refuses a sign-in inside a WebView, and the credential comes back through `hqc-app://signed-in`
  into the WebView's cookies. Behind an OIDC proxy that forwards no cookie (only a bearer token)
  the app cannot sign in.
- The microphone for the client's voice input, links to other sites in a Custom Tab, Back as the
  page's back, the system bars in the colour of the page's `theme-color`.

Files from outside the page's own picker are copied into the app's cache, served to the page at
`/__hqc_native/file/<id>` on the hub's origin (the request never leaves the phone), and handed to
the composer as a paste of files, which the client takes as it takes a pasted screenshot.

The hub's address is asked at the first launch; the launcher icon's long-press menu has
**Change hub**.

## Build

JDK 17 and the Android SDK (platform 36). `local.properties` names the SDK
(`sdk.dir=C:/path/to/android-sdk`), or `ANDROID_HOME` does.

| command | what it does |
|---|---|
| `./gradlew assembleRelease` | `app/build/outputs/apk/release/app-release.apk`, signed with the debug key |
| `./gradlew installRelease` | builds and installs it on the connected phone (`adb devices`) |

Notices need the Firebase project's config: Firebase console → the project → add an Android app
`one.hqc.app` → `google-services.json` into `app/` (kept out of git). Without it the app builds
and works without notices. The hub sends with a service account key of the same project.
