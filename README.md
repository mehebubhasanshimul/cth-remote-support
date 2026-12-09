# CTH Remote Support v2.0.0

সম্মতিভিত্তিক রিমোট সাপোর্ট অ্যাপ — একই APK দুই ফোনে চলবে:

- **Host মোড (বাসার ফোন):** স্ক্রিন শেয়ার করে, ব্যাকগ্রাউন্ডে চলতে থাকে। Start-এর পর অ্যাপ
  নিজে Home-এ minimize হয়ে যাবে (সেটিংসে বন্ধ করা যায়), কিন্তু notification সবসময় দেখা যাবে।
- **Controller মোড (তোমার ফোন):** ফুলস্ক্রিন লাইভ স্ক্রিন, ক্যামেরা, নোটিফিকেশন প্যানেল,
  পুরো টুলবার দিয়ে কন্ট্রোল।

Developer: **MEHEBUB HASAN SHIMUL**

> এটা গোপনে দেখার অ্যাপ না। Host চালু করতে Android-এর স্ক্রিন-ক্যাপচার সম্মতি (consent)
> দিতেই হবে, চলার সময় notification ও Android-এর স্ক্রিন-ক্যাপচার ইন্ডিকেটর সবসময় দেখা
> যাবে, ক্যামেরা চললে ক্যামেরা ইন্ডিকেটরও দেখা যাবে। আইকন/notification লুকানো হয় না,
> keylogging নেই। Notification-এর **Stop** বা অ্যাপের **Stop Host** দিয়ে যেকোনো সময় বন্ধ করা যাবে।

## v2 ফিচার

**Controller:**
- ফুলস্ক্রিন লাইভ স্ক্রিন (immersive, ✕ দিয়ে বের হওয়া), Fit/Stretch, Rotate
- ট্যাপ / লং-প্রেস / সোয়াইপ কন্ট্রোল
- টুলবার: Back, Home, Recents, Notifications, Quick Settings, Lock, Power
- Volume +/-, Wake screen, Torch (flashlight) on/off
- **Front/Back ক্যামেরা** লাইভ দেখা (Host-এ CAMERA permission লাগবে)
- **Host নোটিফিকেশন প্যানেল** (Host-এ Notification access + ফরওয়ার্ড সেটিং ON থাকলে)
- Screenshot সেভ (Downloads), quality presets (Low/Balanced/High/Ultra)
- Latency, FPS, KB/s, session timer স্ট্যাটাস
- Host ডিভাইস তথ্য: মডেল, Android, ব্যাটারি, নেটওয়ার্ক, স্টোরেজ, uptime
- Host-এর অ্যাপের তালিকা থেকে অ্যাপ খোলা
- Clipboard টেক্সট Host-এ পাঠানো, দুই দিকেই চ্যাট মেসেজ
- ছোট ফাইল (সর্বোচ্চ ১ MB) দুই দিকেই পাঠানো — পাওয়ার দিকে Accept লাগবেই

**Host:**
- Foreground service + চলমান notification (Stop বাটনসহ), auto-reconnect
- Start-এর পর auto-minimize (Home), keep-awake wake lock (সেটিংসে বন্ধ করা যায়)
- ফাইল এলে notification-এ Accept/Reject, চ্যাট এলে toast

**সাধারণ:**
- ডার্ক প্রফেশনাল ড্যাশবোর্ড (কার্ড/স্ট্যাটাস), accent color বদলানো
- সেভ করা ডিভাইস প্রোফাইল, কানেকশন হিস্টরি/লগ
- সেটিংস: বাংলা/English, FPS, JPEG quality, resolution (480/720/960/1080),
  reconnect interval, keep-awake, auto-minimize, কন্ট্রোলের আগে confirm,
  নোটিফিকেশন ফরওয়ার্ড (ডিফল্ট **OFF**)

## কীভাবে কাজ করে

```
বাসার ফোন (Host) ──স্ক্রিন/ক্যামেরা JPEG ফ্রেম──▶ Relay (WebSocket) ──▶ তোমার ফোন (Controller)
বাসার ফোন (Host) ◀──control/chat/file──────── Relay              ◀── তোমার ফোন (Controller)
```

- দুই ফোনে একই **Pairing Code** (কমপক্ষে ৬ অক্ষর) + **Password** (কমপক্ষে ৮ অক্ষর)।
  এক code-এ একজন Host + একজন Controller-ই থাকতে পারবে।
- Relay শুধু whitelist করা মেসেজ টাইপ পাঠায়, কিছু সংরক্ষণ করে না।
- নেট ছিন্ন হলে দুই পাশই auto-reconnect করে; সার্ভিস ও consent বেঁচে থাকলে
  বার বার Connect চাপতে হবে না।

## সেটআপ

### ১) Relay server (একবার)
Render-এ **New → Blueprint** দিয়ে এই repo সিলেক্ট করো (`render.yaml`)।
Relay server live: `wss://cth-remote-support-relay.onrender.com` — অ্যাপে default হিসেবে বসানো আছে।
Free plan-এ প্রথম কানেকশনে ৩০–৬০ সেকেন্ড লাগতে পারে; অ্যাপ auto-reconnect করে।

### ২) APK বানানো
`docs/github-actions-build.yml` ফাইলটা repo-তে `.github/workflows/build.yml` নামে বসাও।
Actions APK বানিয়ে **Releases → Latest APK**-তে দেবে।

### ৩) বাসার ফোনে (Host) — একবার সেটআপ
1. APK ইনস্টল করে Server URL, Pairing Code, Password বসাও।
2. **Accessibility** বাটনে গিয়ে **CTH Remote Support Control** ON করো
   (ছাড়া স্ক্রিন দেখা যাবে, tap/swipe হবে না)।
3. **Battery Unrestricted** Allow দাও, **MIUI Autostart** ON করো।
4. ক্যামেরা চাইলে **📷 Camera permission** দাও। চলার সময় Android ক্যামেরা
   ইন্ডিকেটর (সবুজ ডট) দেখাবে — এটা লুকানো যায় না।
5. নোটিফিকেশন চাইলে **🔔 Notification access**-এ গিয়ে
   **CTH Remote Support Notifications** ON করো **এবং** সেটিংসে
   "নোটিফিকেশন Controller-এ পাঠাও" ON করো (ডিফল্ট OFF)। ON থাকলে এই ফোনের
   নোটিফিকেশনের অ্যাপ/টাইটেল/টেক্সট/সময় Controller-এ যাবে — যার ফোন, তার জানা থাকতে হবে।
6. **▶ Start Host** → consent এলে **Start now** দাও। অ্যাপ Home-এ minimize হয়ে যাবে,
   notification-এ "sharing screen" + Stop থাকবে।

### ৪) তোমার ফোনে (Controller)
1. একই Server URL, Pairing Code, Password বসাও (বা সেভ করা ডিভাইস লোড করো)।
2. **▶ Connect** চাপো। লাইভ স্ক্রিন, ডিভাইস তথ্য আসবে।
3. টুলবার/ট্যাপ/সোয়াইপ দিয়ে কন্ট্রোল করো, **⛶ Full** দিয়ে ফুলস্ক্রিন।

## সৎ সীমাবদ্ধতা

- **Background:** foreground service থাকায় অ্যাপ সরিয়ে দিলেও সাধারণত চলে, কিন্তু MIUI
  "Clear all" চাপলে সার্ভিস মেরে ফেলতে পারে — Autostart + Battery Unrestricted জরুরি।
- **লক স্ক্রিন:** কানেকশন থাকে, কিন্তু ছবি কালো/লক-স্ক্রিন দেখা যাবে; PIN দিয়ে আনলক করা যাবে না।
- **রিবুট/consent শেষ:** আবার Start Host চেপে consent দিতে হবে। Android-এর নিয়ম,
  কোনো অ্যাপই এড়াতে পারে না।
- **ক্যামেরা:** Host-এ CAMERA permission না থাকলে চলবে না; Android ক্যামেরা ইন্ডিকেটর
  সবসময় দেখা যাবে। ক্যামেরা ফ্রেম প্রায় ৫ FPS।
- **নোটিফিকেশন:** Notification access + ইন-অ্যাপ সেটিং দুটোই ON না থাকলে কিছুই যাবে না।
- **Clipboard:** কিছু ফোনে Android background থেকে clipboard লেখা ব্লক করতে পারে।
- **ফাইল:** সর্বোচ্চ ১ MB, পাওয়ার দিকে Accept ছাড়া সেভ হবে না।
- Android APK এই মেশিনে কম্পাইল টেস্ট হয়নি (SDK নেই); প্রথম GitHub Actions রানই
  আসল কম্পাইল টেস্ট। Relay সার্ভারের টেস্ট `npm test` দিয়ে যাচাই করা।

## নিরাপত্তা

- শক্ত Password ব্যবহার করো; Pairing Code + Password অন্য কাউকে দিও না।
- সবসময় `wss://` (TLS) ব্যবহার করো।
- যার ফোন, তার জানা ও সম্মতিতেই Host, ক্যামেরা ও নোটিফিকেশন ফরওয়ার্ড চালু করো।

## প্রজেক্ট গঠন

```
app/                  Android অ্যাপ (Kotlin, এক APK-তে Host + Controller)
  MainActivity.kt     ড্যাশবোর্ড UI, Controller, টুলবার, ফুলস্ক্রিন, ফাইল/চ্যাট
  HostService.kt      Foreground service, স্ক্রিন/ক্যামেরা ক্যাপচার, কমান্ড, auto-reconnect
  RemoteAccessibilityService.kt  tap/swipe/long-press/global action
  NotificationForwardService.kt  নোটিফিকেশন ফরওয়ার্ড (সম্মতি + সেটিং ON থাকলে)
server/               Node WebSocket relay + test.js (npm test)
render.yaml           Render Blueprint
docs/github-actions-build.yml  .github/workflows/build.yml হিসেবে বসাতে হবে
```
