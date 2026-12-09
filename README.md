# CTH Remote Support v2.0.0

সম্মতিভিত্তিক রিমোট সাপোর্ট অ্যাপ — একই APK দুই ফোনে চলবে।

- **Host মোড (বাসার ফোন):** স্ক্রিন শেয়ার করে background-এ চলতে থাকে, auto-reconnect হয়।
- **Controller মোড (তোমার ফোন):** ফুলস্ক্রিন লাইভ স্ক্রিন, ক্যামেরা, নোটিফিকেশন প্যানেল আর পুরো কন্ট্রোল টুলবার।

Developer: **MEHEBUB HASAN SHIMUL**

> Host চালু করতে Android-এর স্ক্রিন-ক্যাপচার সম্মতি দিতে হবে। চলার সময় notification ও Android-এর স্ক্রিন-ক্যাপচার/ক্যামেরা ইন্ডিকেটর দেখা যাবে। Notification-এর Stop দিয়ে যেকোনো সময় বন্ধ করা যাবে।

## বর্তমান অবস্থা

- ✅ Relay server Render-এ live: `wss://cth-remote-support-relay.onrender.com`
- ✅ Server URL অ্যাপে default হিসেবে বসানো আছে — আলাদা করে লিখতে হবে না
- ✅ GitHub Actions workflow যোগ করা আছে — push হলেই APK build হয়ে Releases-এ যাবে
- 📥 APK ডাউনলোড: https://github.com/mehebubhasanshimul/cth-remote-support/releases/latest/download/app-debug.apk

## ফিচার

**Controller:** ফুলস্ক্রিন লাইভ স্ক্রিন, ট্যাপ/লং-প্রেস/সোয়াইপ, Back/Home/Recents/Notifications/Quick Settings/Lock/Power, Volume +/-, Wake, Torch, Front/Back ক্যামেরা, Host নোটিফিকেশন প্যানেল, Screenshot সেভ, quality presets, latency/FPS/session timer, Host ডিভাইস তথ্য, Host-এর অ্যাপ খোলা, clipboard/chat, ছোট ফাইল পাঠানো (সর্বোচ্চ ১ MB, পাওয়ার দিকে Accept লাগবে)।

**Host:** Foreground service + চলমান notification (Stop বাটনসহ), auto-reconnect, Start-এর পর auto-minimize, keep-awake, ফাইল এলে Accept/Reject।

**সাধারণ:** ডার্ক প্রফেশনাল ড্যাশবোর্ড, সেভ করা ডিভাইস প্রোফাইল, কানেকশন হিস্টরি/লগ, বাংলা/English, FPS/JPEG quality/resolution/reconnect interval সেটিংস, নোটিফিকেশন ফরওয়ার্ড (ডিফল্ট OFF)।

## সেটআপ

### বাসার ফোনে (Host) — একবার
1. APK ইনস্টল করো। Server URL default বসানোই আছে।
2. Pairing Code (কমপক্ষে ৬ অক্ষর) আর Password (কমপক্ষে ৮ অক্ষর) বসাও।
3. Accessibility-তে **CTH Remote Support Control** ON করো।
4. Battery Unrestricted Allow দাও, MIUI Autostart ON করো।
5. ক্যামেরা চাইলে Camera permission দাও। নোটিফিকেশন চাইলে Notification access ON করে অ্যাপের সেটিংসে নোটিফিকেশন ফরওয়ার্ড ON করো।
6. **Start Host** চেপে consent দাও। অ্যাপ background-এ চলে যাবে।

### তোমার ফোনে (Controller)
1. একই APK ইনস্টল করো।
2. একই Pairing Code আর Password বসাও।
3. **Connect** চাপো — লাইভ স্ক্রিন আসবে, ফুলস্ক্রিন ও টুলবার দিয়ে কন্ট্রোল করো।

## সীমাবদ্ধতা

- ফোন রিবুট হলে বা consent শেষ হলে Host-এ আবার Start + consent লাগবে।
- লক স্ক্রিনে ছবি কালো/লক দেখা যাবে; PIN আনলক করা যাবে না।
- MIUI সার্ভিস বন্ধ করে দিতে পারে — Autostart + Battery Unrestricted জরুরি।
- Render free plan-এ প্রথম কানেকশনে ৩০–৬০ সেকেন্ড লাগতে পারে; অ্যাপ auto-reconnect করে।
- ক্যামেরা ও নোটিফিকেশন ফরওয়ার্ড শুধু Host ফোনের মালিকের জানা ও সম্মতিতে চালু করো।

## নিরাপত্তা

- শক্ত Password ব্যবহার করো; Pairing Code + Password অন্য কাউকে দিও না।
- Relay শুধু জোড়া লাগানো Host/Controller-এর মধ্যে মেসেজ পাঠায়, কিছু সংরক্ষণ করে না।
