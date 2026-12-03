# Local Wi-Fi Browser

A native Android browser that finds web servers on the selected Wi-Fi network and keeps page, resource, and WebSocket traffic on that network. Cellular stays available to other apps. The app does not scan arbitrary subnets or ports, and it does not require a hardcoded SSID, hostname, or address.

## Install on your Android phone

The installer is **`LocalWiFiBrowser.apk`**. On your computer, open the project folder in File Explorer, then open the `dist` folder. The full path inside the project is `dist\LocalWiFiBrowser.apk`.

The APK is built locally and isn't included in Git. If the file is missing, follow [Build and signing](#build-and-signing) below to create it.

1. Plug your Android phone (Android 8 or newer) into your computer with a USB cable and unlock it.
2. On the phone, tap the USB notification and choose **File transfer**.
3. On the computer, open your phone in File Explorer and copy `LocalWiFiBrowser.apk` into the phone's **Download** folder.
4. On the phone, open **Files → Downloads** and tap `LocalWiFiBrowser.apk`.
5. If Android blocks the install, tap **Settings**, turn on **Allow from this source** for the Files app, then go back. Tap **Install**.
6. Tap **Open**. Connect to the same Wi-Fi as the device you want to reach. If the app asks for local network access, tap **Allow**.

The app looks for local web pages automatically. If it doesn't find yours, tap **Rediscover** or enter the page's address and tap **Go**.

Tap **Go** to open an address directly without waiting for automatic discovery. The Wi-Fi proxy still checks where it connects. Tap **Go** again to refresh without resubmitting a form. The first hostname lookup and the server's reply can still take time.

The first load fetches the page and its resources. Once the page is visible, tapping **Go** again requests fresh HTML and lets WebView reuse resources that are still fresh in its cache. The reload notice threshold in `AppConfig.kt` is a target, not a cutoff. For cleartext HTTP page requests, the proxy closes the connection if the server doesn't send any response bytes within 10 seconds by default. **⋮ → Diagnostics** reports initial-load and reload timing separately.

“No server found automatically” only describes discovery. If you already know the address, enter it and tap **Go**. If the app connects but receives no HTTP reply, check that the exact same URL, including its `http://` or `https://` and port, loads on another device on that Wi-Fi.

To update an existing copy, replace the APK in your phone's Downloads with the new one and tap it again. Choose **Update** if prompted; you don't need to uninstall the app.

Application ID: `com.localwifibrowser`. Minimum SDK 26, compile and target SDK 37.

## Architecture

The app is one activity, `BrowserActivity`, running in the private process `:browser`. That process is bound to the selected Wi-Fi network before the WebView is created. A successful bind is not treated as proof of routing.

WebView has a single proxy rule, `http://127.0.0.1:<ephemeral>`, with implicit direct rules removed. `LoopbackProxy` accepts ordinary HTTP and `CONNECT` tunnels for HTTPS and WebSockets. It resolves names on the selected network, accepts only on-link addresses plus the gateway and DHCP server, and connects with a socket bound to that Wi-Fi network. The socket is rejected unless its local address belongs to the Wi-Fi link. TLS is not terminated: the WebView still checks the certificate and hostname. If proxy control is unavailable, browsing stays blocked.

`WifiMonitor` requests a connected `TRANSPORT_WIFI` network and removes the default internet and validated requirements. Each selection has a generation. When Wi-Fi is lost, its link changes, or local-network permission is revoked, the app cancels discovery, closes sockets and the proxy, discards that session's results, and releases the process binding before another session starts.

## Discovery

Discovery stops at the first stage that produces a validated page:

1. Revalidate the last successful URL saved for this access point.
2. Browse `_http._tcp` and `_https._tcp`.
3. Look up verified reverse names for the gateway and DHCP server.
4. Probe the gateway address.
5. Probe the DHCP server address when it differs from the gateway.
6. Ask for a manual URL.

Android NSD is used from API 33 and only accepts records attributed to the selected network. Older releases skip platform NSD. Interface-scoped mDNS is used when the Wi-Fi interface name is known. Unicast PTR queries use `DnsResolver` from API 29 with cache lookup disabled. The DHCP server address is read from API 30. A missing answer is normal, and discovery continues.

Reverse names must forward-resolve back to the queried address on the selected network. `.local` names are resolved with mDNS first and are preferred when several results are equivalent. The advertised scheme and port are kept. When a record has no port, the app tries the saved pairs, initially HTTP 9999, HTTP 80, and HTTPS 443. Those pairs are editable from the menu and persist across recreation.

A probe sends a bounded HEAD and falls back to GET when HEAD times out, is unsupported, or does not yield an HTTP response. An authentication challenge counts as a response. Redirects that leave the selected network reject the candidate. An in-scope redirect to the resolved address keeps the verified hostname. Results are deduplicated inside the successful stage. One result opens; several are shown as choices. Rediscover ignores the saved URL.

The saved URL is stored only under a fingerprint of the network id and a real BSSID. A missing, redacted, or non-MAC BSSID disables persistence for that network. The app does not request location permission and does not use the SSID as the cache key.

Each stage has a 6 second limit and the whole search has a 24 second limit. A slow probe does not discard other results already verified in the same stage. When no gateway is available, discovery still tries the DHCP server address. **⋮ → Diagnostics → Discovery probes** shows which stages ran and how each recent probe ended. The two Android NSD service types are browsed in parallel. Directly entered URLs skip the probe and are saved only after a page loads, when a network cache identity is available. Positive mDNS hostname answers are reused in memory for up to 30 seconds; a network change invalidates the resolver and in-flight results.

## Permissions

- `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`
- `CHANGE_NETWORK_STATE` to bind the browser process
- `CHANGE_WIFI_MULTICAST_STATE` for mDNS
- `ACCESS_LOCAL_NETWORK`, a runtime permission on Android 17 (API 37)

On API 37 the app requests local-network access and shows the denial on the status line with a grant action. Discovery and browsing stay stopped until it is granted. Denying it does not loop the request. WebView uses the host app's grant.

Cleartext HTTP is permitted for local endpoints. HTTPS keeps the system trust anchors and normal hostname checks. Certificate errors cancel the load.

## Limits

- Service-worker network loads are disabled where the provider allows it.
- Downloads and schemes other than HTTP, HTTPS, and `about` are blocked.
- WebRTC media uses UDP and is not carried by the HTTP proxy.
- Chunked request bodies are rejected.
- A complete HTTP response ends at its declared byte count, final chunk, or headers for bodyless responses. The proxy closes the upstream socket at that point even if the server leaves it open. Responses with no length or chunk framing still end when the server closes the connection.
- Cleartext HTTP page and conventional favicon GETs to the same host and port wait their turn until the previous request starts responding or its socket closes. Abandoning a plain HTTP request closes its upstream socket. HTTPS and WebSocket tunnels aren't subject to the page-response timer.
- Starting another top-level load with **Go** retires the previous page's open proxy connections, including WebSockets. The new page opens its own connections. A tunnel that closes in one direction has a short drain period for final bytes before both sockets are closed.
- Repeated **Go** taps for the same address are ignored during an ongoing load and briefly after it finishes. If a load remains stuck, another **Go** can replace it after the retry window. A manual load waits for canceled discovery probes to close first. Upstream sockets are tracked before TCP connect so cleanup covers attempts still connecting.
- The proxy is only a path to vetted addresses on the selected Wi-Fi network.
- Platform discovery, unicast reverse DNS, DHCP address, and advertised hostnames are skipped on Android versions that cannot scope them. mDNS still runs when the interface is known.

## Build and signing

To change app defaults, edit [`AppConfig.kt`](app/src/main/java/com/localwifibrowser/config/AppConfig.kt). It groups browser timeouts and limits, discovery timing and default ports, and Wi-Fi startup timing. Fixed HTTP and DNS protocol values are separate in [`NetworkProtocol.kt`](app/src/main/java/com/localwifibrowser/config/NetworkProtocol.kt). UI spacing is in [`dimens.xml`](app/src/main/res/values/dimens.xml).

On this Windows machine the build uses the Android Studio JBR and the SDK under `%LOCALAPPDATA%\Android\Sdk`. `build.ps1` points Gradle at those, creates an `android-37` platform junction when the SDK only has `android-37.0`, and runs unit tests, lint, and the release build:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

The script keeps the release identity outside the repo, at `%USERPROFILE%\.localwifibrowser\release.keystore`. The matching passwords live only in `%USERPROFILE%\.localwifibrowser\signing.properties`, which the script copies to the gitignored `keystore.properties`. If the keystore is present but that properties file is missing, the script stops instead of minting a new identity. Do not commit the keystore or either properties file.

The signed universal APK is copied to `dist\LocalWiFiBrowser.apk`. To install from the command line instead, run this from the project folder with `adb` available and USB debugging enabled on your phone:

```powershell
adb install -r dist\LocalWiFiBrowser.apk
```

Gradle is 9.6.0, pinned by checksum. Android Gradle Plugin is 9.5.3 and supplies Kotlin. Release builds are minified with the default optimize rules.

The emulator check is separate from `build.ps1`. With an API 37 emulator booted:

```powershell
.\gradlew.bat --no-daemon :app:connectedDebugAndroidTest
```

## What was verified

These checks ran on this machine:

- JVM tests cover discovery order and early exit, deduplication, advertised ports, PTR forward checks, mDNS answer caching and expiry, gateway and DHCP fallback, HEAD-to-GET fallback, configured port pairs, URL parsing, same-Wi-Fi reload matching, cache isolation, cancellation and late Android callbacks, redirect policy, and proxy forwarding, alternate-address connection, empty origin responses, rejection, and teardown.
- `:app:lintDebug`.
- API 37 emulator `Medium_Phone_API_37.0`: the `:browser` process starts, and the address bar and Rediscover control are present without a filled-in server URL. The test grants `ACCESS_LOCAL_NETWORK` before launch.
- Signed update on the API 37 emulator: a local HTTP fixture reproduced `ERR_EMPTY_RESPONSE` on 1.0.0 and loaded successfully on 1.0.1. A fixture that really closes without replying shows HTTP 502 instead of reporting that the page opened.
- Reload on the API 37 emulator: a fixture that only answered the first discovery probe loaded once on 1.0.1 and rejected the second **Go**. On 1.0.2 the second **Go** sent a fresh GET without repeating the HEAD probe and rendered the updated page.
- Direct navigation on the API 37 emulator: 1.0.2 timed out at HEAD against a local test server that only answered GET. On 1.0.3 the same address opened and refreshed without a HEAD probe; an off-link address was still blocked with HTTP 403.
- On the API 37 emulator, 1.0.4 found and opened a gateway fixture that ignores HEAD by falling back to GET. A manual request to a server that accepted the connection but sent no HTTP showed an explicit HTTP 504.
- On the API 37 emulator, 1.0.5 showed the first page and refreshed it in under two seconds against a responsive LAN fixture. A fixture that waited three seconds showed the slow-load notice, then loaded when the response arrived.
- On the API 37 emulator, 1.0.6 closed an unanswered page connection after about 1.75 seconds without a follow-up favicon request. Canceling a stalled load closed its socket before the replacement page connected. Healthy navigation and refresh still worked.
- On the API 37 emulator, 1.0.7 displayed a fixture with deliberately delayed HTML and CSS in 4.88 seconds on the first load. The reload displayed fresh HTML in 0.58 seconds without requesting the cached stylesheet again.
- In 1.0.8 the JVM regression tests verified DHCP discovery with no gateway and one stalled port. The API 37 emulator confirmed that Diagnostics shows each probe result and reports when the DHCP address is the same as the gateway and doesn't need a duplicate check.
- In 1.0.9 the JVM tests verified fixed-length, chunked, and bodyless response framing. The API 37 emulator loaded and refreshed an HTML page with CSS and JavaScript from a fixture that left completed connections open. The fixture logged that the proxy closed all six sockets without waiting for a server-side close.
- In 1.0.10 the API 37 emulator loaded a page with a persistent WebSocket and refreshed it twice. The fixture confirmed that each previous socket closed before the next page was requested, and every new page received a WebSocket message.
- In 1.0.11 five rapid **Go** taps produced one request on the API 37 emulator. A later deliberate reload produced one new request, and the fixture had no open sockets after either response. The JVM suite also verified retirement closes a socket registered by a connector that hasn't returned yet.
- `apksigner` verification of `dist\LocalWiFiBrowser.apk`. The package is `com.localwifibrowser`, version `1.0.11` (code 12), min SDK 26, target SDK 37. It is signed with APK Signature Scheme v2 by one RSA 2048 key. The certificate SHA-256 is `17c18dc1053a9ef7e35b3a45260ed792fc049b2497807ff055ab8a3501e69cbb`, and the private key remains at `%USERPROFILE%\.localwifibrowser\release.keystore`.

## What still needs a phone

The emulator does not provide a Wi-Fi network alongside cellular, so these checks have not been run:

- Offline Wi-Fi while cellular is connected, including page resources.
- HTTP, HTTPS, WebSocket, and secure WebSocket to a server on that Wi-Fi.
- Rejection of an invalid TLS certificate or hostname.
- No cellular fallback when Wi-Fi is lost or replaced.
- Several servers in one stage, then gateway, DHCP, and manual entry on real access points.
- Reconnect or switch networks without showing stale results or replaying a POST or upload.
