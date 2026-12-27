# بناء Warsha AI في Android Studio

## قبل أن تبدأ

- **Android Studio Quail 2 ‏(2026.1.2) أو أحدث.** الإصدارات الأقدم لا تفتح المشروع، لأنه يستعمل Android Gradle Plugin ‏9.3.1.
- ذاكرة 16 غيغابايت، وقدّر 30 غيغابايت فارغة على القرص، وإنترنت جيد لأول بناء.
- من **Settings > Languages & Frameworks > Android SDK** ثبّت:
  - في SDK Platforms: ‏**Android 16 ‏(API 36.0، وليس 36.1)**. بدونه تفشل المزامنة فوراً.
  - في SDK Tools مع تفعيل **Show Package Details**: ‏Build-Tools ‏`36.0.0`، ‏NDK ‏`29.0.14206865`، ‏CMake ‏`3.31.6`.

## البناء

1. فك الضغط في مسار قصير مثل `C:\W`. أسماء الملفات طويلة، وWindows يرفض المسارات الطويلة.
2. **File > Open** واختر مجلد `Warsha-AI`.
3. إذا اقترح Android Studio ترقية AGP فارفضها.
4. من **Settings > Build Tools > Gradle** تأكد أن **Gradle JDK** هو 21.
5. انتظر المزامنة. في **Build Variants** يجب أن يظهر `v8Small` أمام ‎`:app`.
6. **Build > Generate App Bundles or APKs > Generate APKs**. البناء الأول طويل.

الناتج: `app/build/outputs/apk/v8/small/CodeOnTheGo-v8-small-….apk`

أو من تبويب Terminal ‏(على Windows اكتب `gradlew.bat` بدل `./gradlew`):

```sh
./gradlew :app:assembleV8Small
```

## لماذا هو صغير

| | `v8Small` | `v8Debug` | `v8Release` |
|---|---|---|---|
| حذف الكود والموارد غير المستعملة | نعم | لا | نعم |
| JDK وSDK وGradle للهاتف داخل APK | لا | لا | نعم، مئات الميغابايت |
| المعالجات | ‏arm64 فقط | ‏arm64 فقط | ‏arm64 فقط |

لهواتف 32 بت القديمة اختر `v7Small`.

## أدوات الهاتف: ملف منفصل ضروري

يحتاج التطبيق JDK وSDK وGradle ليبني المشاريع على الهاتف. حجمها نحو 1.1 غيغابايت، ولذلك هي خارج الـAPK. ابنِ الـAPK أولاً، ثم:

```sh
./gradlew :app:assembleV8Assets
```

ينزّلها هذا الأمر من خادم مشروع Code on the Go الأصلي ويجمعها في `app/build/outputs/assets/assets-arm64-v8a.zip`.

## التثبيت

1. احذف Code on the Go الرسمي إن كان مثبتاً، فالمعرّف واحد. مشاريعك في `/sdcard/CodeOnTheGoProjects` تبقى.
2. انسخ `assets-arm64-v8a.zip` **دون فك ضغطه** إلى مجلد Download في الهاتف.
3. ثبّت الـAPK وافتحه وأكمل الإعداد.

## قبل إعطائه لغيرك

وقّعه بمفتاحك: **Build > Generate Signed App Bundle or APK > APK** ثم اختر `v8Small`. المفتاح التجريبي الذي يُستعمل تلقائياً منشور للجميع.
