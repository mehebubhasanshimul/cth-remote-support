# CTH Remote Support v3.3.0 — শুধু Controller অ্যাপ

এই অ্যাপ দিয়ে **শুধু কন্ট্রোল** করা যাবে। বাসার ফোনে থাকবে আলাদা **CTH Host** অ্যাপ — এই অ্যাপে আর কোনো Host অপশন নেই।

Developer: **MEHEBUB HASAN SHIMUL**

📥 APK ডাউনলোড: https://github.com/mehebubhasanshimul/cth-remote-support/releases/latest/download/app-debug.apk

## 🎮 v3.3.0 — Controller-only

- অ্যাপ খুললেই সরাসরি **Controller** স্ক্রিন। উপরে বড় **🏠 CTH Host-এ কানেক্ট করুন** বাটন — বাসার ফোনে CTH Host চালু থাকলে এক চাপেই কানেক্ট, কোড/PIN লিখতে হবে না।
- আগের Host মোড, Host কার্ড, কোড/PIN দেখানো, Host সেটিংস — সব সরিয়ে দেওয়া হয়েছে। এই ফোনকে Host বানানো যাবে না।
- কোড/PIN হাতে লিখে Connect, QR স্ক্যান, সেভ করা ডিভাইস/Device Book আগের মতোই আছে। Host-এর কোড/PIN বদলে থাকলে হাতে লিখুন বা QR স্ক্যান করুন।
- Permission চেকলিস্ট এখন শুধু Controller-এর জন্য: নোটিফিকেশন, ক্যামেরা (QR স্ক্যান), ইনস্টল অনুমতি (আপডেটের জন্য)। বাসার ফোনের permission ওই ফোনের CTH Host অ্যাপে দিতে হবে।

## ব্যবহার

1. বাসার ফোনে **CTH Host** অ্যাপ চালু রাখুন (ওই অ্যাপ খুললেই permission চাইবে, দিলেই নিজে চালু হবে)।
2. এই ফোনে **🏠 CTH Host-এ কানেক্ট করুন** বাটনে চাপ দিন। প্রথমবার সার্ভার জাগতে ৩০–৬০ সেকেন্ড লাগতে পারে — "সার্ভার জাগছে…" দেখালে অপেক্ষা করুন, বার বার চাপবেন না।
3. স্ক্রিন এলে ট্যাপ/সোয়াইপ/লং-প্রেস/ড্র্যাগ, দুই আঙুলে pinch zoom ও scroll করে কন্ট্রোল করুন।

## ফিচার (সব ফ্রি)

- ফুলস্ক্রিন লাইভ স্ক্রিন, Back/Home/Recents/Notifications/Quick Settings/Lock/Power
- Volume +/-, Mute, Wake, Torch, Brightness, Rotate hint, Fit/Stretch
- Front/Back ক্যামেরা, Host নোটিফিকেশন প্যানেল, Screenshot (আঁকাসহ সেভ/Share)
- ⌨️ লেখা পাঠানো, clipboard দুই দিকে, chat, ফাইল পাঠানো/পাওয়া (সর্বোচ্চ ১ MB, Accept লাগবে)
- Host-এর অ্যাপের তালিকা খুঁজে খোলা, Quick macro (Wi-Fi/Bluetooth/Display/Sound), Device info
- Quality preset 🚀 Turbo / ⚖ Balanced / 🖥 HD, auto-quality, bandwidth saver, live HUD ও Diagnostics (ping/FPS/kbps/dropped/reconnect)
- নেট কাটলে নিজে reconnect, বড় 🔄 Reconnect বাটন, নেট ফিরলেই সাথে সাথে কানেক্ট
- Pro Dashboard, Device Book, Remote Job Tools (টাইমার/বিল/নোট/checklist/audit log), Annotation
- বাংলা/English, Update Center (অ্যাপের ভেতর থেকে আপডেট), হিস্টরি ও লগ
- কোনো বাটন কাজ না করলে কারণ বাংলায় দেখাবে — চুপ করে fail হবে না। বাসার ফোন কানেক্ট না থাকলে কন্ট্রোল বাটনে চাপ দিলে সেটাও জানিয়ে দেবে।

## সমস্যা হলে

- **"বাসার ফোন এখনো কানেক্ট হয়নি"** — ওই ফোনে CTH Host চালু আছে কিনা, ইন্টারনেট আছে কিনা দেখুন।
- **"কোড বা PIN ভুল"** — Host-এর কোড/PIN বদলে থাকলে one-tap কাজ করবে না; হাতে সঠিক কোড/PIN বসান।
- **স্ক্রিন ধীর/লেট** — 🚀 Turbo quality চাপুন। Diagnostics-এ ping বেশি (৬০০ms+) মানে নেটই ধীর।
- **প্রথম কানেকশনে দেরি** — free সার্ভার ঘুম থেকে উঠতে ৩০–৬০ সেকেন্ড লাগতে পারে, এটা Render free plan-এর সীমাবদ্ধতা।
- **লক স্ক্রিন** — ছবি কালো/লক দেখা যাবে; PIN দিয়ে আনলক করা যাবে না।

## নিরাপত্তা ও সীমাবদ্ধতা

- বাসার ফোনে CTH Host-এর notification ও Android-এর স্ক্রিন/ক্যামেরা ইন্ডিকেটর সবসময় দেখা যাবে — লুকানো হয় না। যার ফোন, তার জানা ও সম্মতিতেই কানেক্ট করুন।
- Relay শুধু জোড়া লাগানো Host/Controller-এর মধ্যে মেসেজ পাঠায়, কিছু সংরক্ষণ করে না।
- এই ভার্সনটি build মেশিনে Android compile/device test করা হয়নি — GitHub Actions-এর প্রথম রান ও ফোনে টেস্টেই চূড়ান্ত যাচাই হবে।
