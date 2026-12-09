# Remote photo delivery

Automatic Copy Camera can connect a paired phone and PC on different networks. The phone tries the local receiver first, then uses WebRTC for remote delivery if the local receiver could not be reached. ICE tries direct connections and can use TURN to relay when needed. The phone and PC authenticate their WebRTC offers and answers using their pairing. Photos stay within the encrypted WebRTC connection and the signaling service forwards only connection messages.

## Deploy the services

You need a public Linux host with Docker Compose and DNS names for signaling and TURN. Both can point to the same host. The laptop running the clipboard receiver does not need a public address or a router port forward.

1. Copy `.env.example` to `.env`. Set both hostnames and the TURN host's public IPv4 address. Run `openssl rand -hex 32` three times. Use separate outputs for `ACC_SIGNAL_KEY`, `ACC_TURN_PASSWORD`, and `ACC_INVITE_KEY`. Keep `.env` private.
2. On the server, allow TCP 80 and 443 for HTTPS, TCP and UDP 3478 for TURN and STUN, and UDP 49160–49200 for TURN relay traffic. If the server sits behind NAT, forward those ports and configure coturn's public-to-private address mapping for its local relay address.
3. Run `docker compose up -d --build` from this directory. Caddy obtains the certificate for the signaling hostname. Both endpoints must be able to reach that hostname. Caddy terminates HTTPS and forwards requests to signaling over Docker's private network.
4. If your network only permits outbound connections on TCP 443, the example TURN endpoint on 3478 may be unreachable. A separately hosted TURN server with a trusted TLS certificate on TCP 443 can be configured as `turns:turn.example.net:443?transport=tcp`.

The signaling API holds active WebSocket registrations in memory. Keep a single instance for this deployment. A restart disconnects active negotiations and the PC reconnects. TURN forwards encrypted packets while a connection is active.

## Pair for the first time over the internet

Configure the PC with the deployment settings in the next section, then restart the companion. Use Android 0.5.0 or newer, the updated Linux companion, and the updated signaling server. To upgrade a running deployment, add a new random `ACC_INVITE_KEY` to the server’s `.env` and its matching `invite_key` to the PC’s `remote.json`, then rebuild the signaling service with `docker compose up -d --build signaling`.

1. In the Linux companion, choose **Pair via configured server**.
2. Open the invite link on Android and tap **Open in Automatic Copy Camera**, or paste the link under **Pair over internet**. You can also scan the QR with the phone’s camera app to open the link.
3. Compare the verification phrase shown on both screens. Confirm on Android and click **Matches · approve phone** on the PC. The app enables remote delivery as part of pairing.

The invite expires after five minutes and is intended for one phone. The verification phrase authenticates the key exchange. The signaling service receives an encrypted grant that only the approved phone can open. Keep the invite link private and compare the phrase directly with the other screen or over a trusted call.

## Configure the PC and enable remote on already paired devices

1. To add remote delivery to an existing local pairing, use Android 0.4.0 or newer and the updated Linux companion. For a new pairing, configure the PC before pairing over the internet.
2. Copy `remote.example.json` to `${XDG_CONFIG_HOME:-$HOME/.config}/automatic-copy-camera/remote.json` on the PC and set its fields to match your deployment. Use `chmod 600` on the file. Leave `turn`, `user`, and `password` empty only for a direct-only setup. The PC uses `invite_key` to create invites and keeps it out of the phone configuration.
3. For an already paired phone, restart the companion and wait for **Remote ready**. Open **Remote setup QR**. On the phone open **Settings → Scan remote setup QR**. Keep the QR private because it contains the deployment's signaling and TURN credentials.
4. Leave the companion window open or minimized and the laptop awake. Switch the phone to mobile data or another network, take a photo, and wait for **Copied to PC** before pasting on the laptop.

Use **Disable remote delivery** on Android to remove the saved remote settings. To stop remote on the PC, remove or rename `remote.json` and restart the companion.
