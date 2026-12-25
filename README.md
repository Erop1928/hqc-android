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
- **Downloads and Open with progress.** A press of Download or Open shows at once (the hub is
  asked for the link first); the link goes to the app straight from the page's click, without
  the WebView's own request before it. A strip over the page and a notification show the share
  done, the size, the speed and the time left, with Cancel; a saved file's notification opens
  it. An opened file is kept in the cache, so the next Open of it is instant.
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
- **Give the phone to the agent.** The session's More menu has **📱 Give the phone**, and the
  attach panel's row has **Phone**, which puts the message into the composer for the owner to
  write the task under it. The agent of that session gets the phone's screen (a screenshot and
  the tree of what is on it) and taps, types, scrolls and opens apps, to help with an app in a
  language the owner does not read (order a taxi, find a shop). It works through the app's
  accessibility service (Settings → Accessibility → hqc, once; a sideloaded APK needs *Allow
  restricted settings* in the app's info first) and the `phone` MCP server (`phone-mcp/` here)
  the hub gives its sessions. The app posts a one-time code into the session; the agent's
  `phone_attach` with that code binds the phone to that session, and takes it again with the
  same code after the hub reconnects. A card over every app shows what the agent does and says,
  **Pause** (the agent waits), **Stop** (the turn stops at once), ✕ (the phone is taken back),
  fold (a round button at the edge; it unfolds itself when the agent asks something) and a field
  to write to the agent: the first letter stops the turn, Send sends the message. When the task
  is done the agent gives the phone back with `phone_release`. The phone refuses every action
  while hqc itself or the hub's site in a browser is on the screen, where the agent could allow
  its own requests; it is told never to confirm a payment, an order, a sign-in or a permission.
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

## The phone's MCP server

`phone-mcp/phone_mcp.py` (Python, aiohttp; `phone-mcp/Dockerfile`) serves two ports:

| listen | env | who connects |
|---|---|---|
| `127.0.0.1:8790` `/mcp` | `MCP_BIND` | the hub, as a remote MCP server (Streamable HTTP) |
| `0.0.0.0:8791` `/phone/ws` | `PHONE_BIND` | the app, a WebSocket through the hub's proxy |

Run it in the hub container's network (`network_mode: "service:hqc-hub"`), so the hub reaches it
at `http://127.0.0.1:8790/mcp` (the hub takes plain http only to a loopback host). The proxy in
front of the hub routes `/phone/` to port 8791 behind the same sign-in, with the WebSocket upgrade
and long timeouts, and passes the signed-in identity as `Authorization: Bearer <ID token>`;
`ALLOWED_EMAILS` (comma-separated) or `ALLOWED_EMAILS_FILE` (one a line, as oauth2-proxy's
emails file) names who may connect a phone. Behind Cloudflare Access the email comes from
`Cf-Access-Jwt-Assertion`, or from the header `EMAIL_HEADER` names. `HUB_PROBE` (`127.0.0.1:8080`)
makes the server exit when the hub's port is gone for a minute, so that Docker starts it again
in the namespace of the restarted hub. Then hqc's Settings → MCP
servers: `phone`, `http://127.0.0.1:8790/mcp`, for the projects that need it; the sessions'
environment needs `hub_mcp = true`, and a session already running picks the server up after a
restart.
