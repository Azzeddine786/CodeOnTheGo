# خطة دمج ورشة في Code on the Go

القاعدة: `appdevforall/CodeOnTheGo@cdd31e0`، الفرع `stage`، ‏27 ديسمبر 2026. وُسمت نقطة الرجوع بـ`warsha-base`.

## المعماريتان

| | Code on the Go | ورشة |
|---|---|---|
| الشكل | تطبيق من نحو 80 وحدة. ‏Views مع Compose للشاشات الجديدة، Koin، وStateFlow، وEventBus | محرك Kotlin/JVM بلا Android، وشاشات Android رقيقة فوقه |
| البناء | `GradleBuildService` يقود Gradle حقيقياً في عملية منفصلة. خانة بناء واحدة | واجهة `BuildExecutor` بلا افتراض عمن ينفذها |
| الملفات | المحرر يملك النص غير المحفوظ في الذاكرة | `Workspace` يقرأ القرص ويكتب عليه |
| الحالة | نماذج عرض في الذاكرة، وRoom للمشاريع الأخيرة | نقاط استعادة على القرص بعد كل خطوة |

## نقاط التكامل

| الحاجة | نقطة موجودة في Code on the Go | ما نضيفه |
|---|---|---|
| تشغيل Gradle للوكلاء | `GradleBuildService.withInternalBuild` و`executeTasks` | `WarshaBuildExecutor` ينتظر خانة البناء، ويلغي بناءه هو فقط |
| مخرجات البناء | `BuildOutputLocation.treeFor`: المخرجات خارج مجلد المشروع | البحث في المكانين |
| نص غير محفوظ في المحرر | `EditorHandlerActivity.saveFileResult` | يُحفظ قبل أن يقرأه الوكيل أو يعدّله |
| تعديل على القرص والملف مفتوح | لا توجد دالة لملف واحد | `reloadFromDisk(file)`، ولا تمس نصاً غير محفوظ |
| شجرة الملفات وخوادم اللغة | أحداث `FileCreationEvent` و`FileDeletionEvent` | إرسالها بعد كل تطبيق |
| مزامنة Gradle بعد تعديل ملفاته | `editorViewModel.isSyncNeeded` | ضبطها |
| تشغيل التطبيق وسجله | `IDEApiFacade.runApp` و`LogsProvider` | أداتا `run_app` و`read_app_log` |
| العمل المؤجل | WorkManager مهيأ في التطبيق | استبدال JobScheduler به: معرّفات المهام تتعارض إذا اجتمعا |
| التنقل | `MainScreenActions` و`EditorSidebarActions` | عنصر واحد في كل منهما يفتح مركز ورشة |

## ما لا يُمس

المحرر، وخوادم Java وKotlin وXML، وJDK، وSDK، وGradle، وTerminal، وشجرة الملفات، وGit، ومصمم الواجهات، وLogcat، وواجهة الإضافات. لا تُحذف أي وحدة، ولا يُنقل أي ملف أصلي.

## الوحدات الجديدة

- `:warsha:engine` ‏(JVM): المحرك مع اختباراته.
- `:warsha:ui` ‏(مكتبة Android): الشاشات والخدمة. لا تعرف شيئاً عن `:app`؛ تتحدث مع واجهة `IdeHost` فقط.
- `org.appdevforall.codeonthego.warsha` داخل `:app`: تنفيذ `IdeHost`. هذا هو المكان الوحيد الذي يعرف الطرفين.

كل موارد `:warsha:ui` تبدأ بـ`warsha_`، لأن أسماء مثل `cancel` و`share` موجودة في الأصل وكانت ستستبدل نصوصنا بصمت.

## قيود تحددها القاعدة

1. **لا يمكن تغيير `applicationId`.** حزم Terminal مبنية على المسار `/data/data/org.appdevforall.codeonthego`. النتيجة: التطبيق الجديد لا يُثبَّت بجانب Code on the Go الأصلي، ويجب حذف الأصلي أولاً. تغيير المعرّف يتطلب إعادة بناء `terminal-packages`.
2. **`targetSdk` يبقى 28.** لا نشر على Google Play.
3. **البناء يعمل على المشروع المفتوح في المحرر فقط.** مهمة تُستأنف بعد إغلاق العملية تكمل التخطيط والتعديل، ثم تنتظر فتح المشروع قبل البناء (`WAITING_BUILD`).
4. **أدوات البناء للهاتف** ‏(SDK وGradle وbootstrap) ليست في المستودع. تُنزَّل من `dev-assets.appdevforall.org`، وهو خادم المشروع الأصلي.

## المراحل

كل مرحلة commit مستقل. اكتملت كتابتها كلها في 27 ديسمبر 2026؛ ما اختُبر منها وما لم يُختبر في [STATUS.md](STATUS.md).

1. هذه الخطة والتراخيص.
2. المحرك واختباراته كوحدة.
3. المحرك: انتظار البناء، ومزامنة المحرر، وخطط البناء، ونتائج الاختبارات، ومستودع SDK.
4. الشاشات كوحدة.
5. الربط داخل `:app`.
6. الهوية وCI.
7. التوثيق وحالة الاختبارات.
