# PALLET PRO — باليت برو

Native Android app for the **Ahmed Hamdan** wooden-pallet marketplace in France.

- **Languages:** Arabic (default, RTL), French, English, Italian — switchable in-app.
- **Sign-in:** Trader / Buyer roles with Gmail sign-in (email session; real Google
  OAuth plugs in via `ApiConfig.GOOGLE_WEB_CLIENT_ID`).
- **Pricing:** sellers price **per piece** or **wholesale tiers by quantity**
  (e.g. 1+ €14, 100+ €12.50, 500+ €10.50). The order flow applies the tier
  matching the buyer's quantity automatically.
- **Commission gating:** every order is HELD and invisible to the seller until
  the buyer pays the app commission (10% — €100 per €1000). Only then is the
  order released and contact details unlocked. Same rule for offers on the
  buy-requests board (offers stay anonymized until the deal commission is paid).
- **Photos:** add listings/requests with camera capture or file/gallery picker.
- **Notifications:** new listings broadcast a notification to ALL clients
  (in-app notification center with unread badge + Android system notification).
- **Online-ready:** local mode works fully offline; point
  `ApiConfig.BASE_URL` at the backend to enable sync (`SyncManager`).

Build: `./gradlew assembleRelease` — CI (GitHub Actions) builds the signed APK
and publishes it to the **v1.0** release.

## Permanent download link

Every release ships the APK twice: versioned (`PalletPro-vX.Y.Z.apk`) and with
the constant name **`PalletPro.apk`**. The constant asset makes this a
permanent address that always serves the newest release's APK — never change
it in future releases:

https://github.com/eslamfifty40-byte/PalletPro/releases/latest/download/PalletPro.apk

The in-app updater checks the version via the GitHub `releases/latest` API
and downloads updates from this same permanent address.
