# RoyalWorld v1.1 - kya fix hua

## Courses / tests open nahi hote the
- Course ka `pageUrl` (e.g. `/reasoning-spl-60.html`) APK me `file:///reasoning-spl-60.html` ban jata tha -> ab live site se khulta hai.
- Mock tests `assets/test/...` (jo APK me hai hi nahi) se load hone ki koshish karte the -> ab seedha live URL.

## Downloads
- Video: stream dhoondhne ke 2 raste ab parallel chalte hain (pehle ek-ek karke, slow API pe 30s+ wait). 8 parallel segments, 64KB buffer.
- PDF: 64KB buffered write, Drive error page ko PDF bana ke save nahi karta, half-file delete hoti hai.
- Cancel: notification ab turant hat jata hai (pehle STOP_FOREGROUND_DETACH + late progress update use wapas post kar deta tha). Cancel pe sockets turant band.
- App ke andar ab Cancel button hai (download button dubara tap karo, ya Offline Vault me "Cancel").
- MP4 offline downloads ka metadata `classId` missing tha, isliye "offline" dikhte hi nahi the -> fixed.

## Smooth
- Download progress ab poori list re-render nahi karta (sirf % label update) -> jank/flicker khatam.
- Play dabane par UI freeze (sync network call) hata diya.
- WebView ko forced hardware layer nahi, background me onPause/onResume.
- Local video server ab sirf 127.0.0.1 pe (pehle Wi-Fi pe sabko khula tha), Range + header-drain fix.

## Other bugs
- Notification tap / relaunch pe app reload hota tha (screen reset) -> fixed.
- Deep link (unlock key) page load se pehle aata to kho jata tha -> fixed. JS injection risk bhi band.
- Renderer crash pe app crash -> ab auto recreate. tel:/mailto:/intent: links handle.
- Android 7-9 pe PDF save permission. versionCode 1 -> 2.
