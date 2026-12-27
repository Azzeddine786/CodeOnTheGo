# تقرير الاختبارات

27 ديسمبر 2026. البيئة: Linux، JDK 21، Gradle 8.14.9 الحقيقي، ومترجم Kotlin 2.0.21. لا يوجد هاتف ولا وصول إلى Google Maven.

## النتيجة

| المجموعة | النتيجة | كيف شُغّلت |
|---|---|---|
| محرك ورشة (`:warsha:engine`) | **43 نجح، 0 فشل، 0 متجاوز**. أُعيدت 3 مرات بالنتيجة نفسها | مترجم Kotlin مباشرة، ومشغّل اختبارات صغير بديل عن JUnit |
| الجسر مع خدمة البناء (`WarshaBuildExecutorTest`) | **9 نجح، 0 فشل** | JUnit 4.13.2، مع خدمة بناء بديلة تنفذ واجهة `BuildService` الأصلية |
| شاشات ورشة (`:warsha:ui`) | تُترجم دون أخطاء أو تحذيرات | مقابل Android API 33 وواجهات AndroidX مختصرة كتبتها. **لم تُعرض على شاشة** |
| الربط داخل `:app` | يُترجم دون أخطاء أو تحذيرات | مقابل واجهات مختصرة لأصناف Code on the Go. كل توقيع يُطابَق آلياً مع الملف الأصلي أولاً |

## على GitHub وعلى هاتف افتراضي

- **البناء:** نجح بناء المستودع كله بـGradle 9.6.1 وAGP 9.3.1، ومعه اختبارات المحرك والجسر وحزمة أدوات الهاتف.
- **الهاتف الافتراضي:** ‏Android 12، ‏`google_apis x86_64` مع ترجمة arm64. يقود `scripts/warsha-smoke.py` الشاشات باللمس كما يفعل المستخدم، على `v8Small` نفسه:

```
PASS launch
PASS setup-page
PASS hub
PASS ai-settings
PASS sdk
PASS signing
PASS create-key
PASS keytool-opens-key
PASS release
PASS background-service
PASS provider
PASS key-is-encrypted
PASS runs-with-screen-off
PASS key-reaches-provider
PASS resumes-after-kill-by-itself
PASS resumes-when-opened
PASS nothing-changed-before-approval
PASS asks-for-review
PASS edit-applied-after-approval
PASS waits-for-the-editor-to-build
PASS no-crash
```

نموذج الذكاء في هذا الاختبار خادم يرد بنص مكتوب مسبقاً: يثبت الاتصال والتنفيذ، ولا يثبت جودة نموذج حقيقي.

**لم يُختبر:** هاتف حقيقي، وبناء مشروع من داخل التطبيق، وTerminal والمحرر، ومزود ذكاء حقيقي، واختبارات Code on the Go الأصلية.

## اختبارات الدمج المطلوبة

| المطلوب إثباته | النتيجة |
|---|---|
| عمل محرر الأكواد الأصلي | لم يُختبر. كود المحرر لم يتغير، وأضيفت إليه دالة واحدة |
| عمل Gradle الأصلي | لم يُختبر على هاتف. حلقة البناء والإصلاح اختُبرت مع Gradle حقيقي هنا |
| عمل Terminal الأصلي | لم يُختبر. لم يتغير |
| اتصال الوكلاء بمزود حقيقي عند توفر مفتاح | لم يُختبر لعدم وجود مفتاح. صيغ الطلبات والردود اختُبرت عبر HTTP مع خادم محلي |
| الوكلاء يعدّلون ملفات المشروع فعلياً | نجح: ملفات حقيقية على القرص، مع كشف التعارض والتراجع |
| بناء APK وAAB | بُني APK التطبيق نفسه على GitHub. بناء مشروع من داخل التطبيق لم يُختبر |
| التوقيع الصحيح | نجح: APK وAAB حقيقيان وُقّعا وتحققت منهما `apksig` و`jarsigner` |
| تشغيل الاختبارات | نجح: Gradle حقيقي شغّل اختبارات، وقُرئت تقارير XML التي أنتجها |
| استعادة المهام بعد توقف العملية | نجح: `kill -9` لعملية تعمل، ثم أكملت عملية جديدة المهمة، على JVM وعلى الهاتف الافتراضي |

## فحص إضافي للتوقيع

قورن فاحص APK الخاص بورشة مع `apksig` من Google على ملفات اختبار Google نفسها: اتفقا في 336 من 336 ملفاً مقروءاً. نحو 20 ملفاً آخر تالفة عمداً أو بخوارزمية PSS أعطت خطأ واضحاً ولم تُحسب.

## أخطاء كشفتها الاختبارات والمراجعة وأُصلحت

- مهمة تنتظر الموافقة ومهمة أخرى تعتمد عليها كانتا تُدخلان المشرف في حلقة بلا نهاية.
- وكيل كان يستطيع إضافة تعديل بعد موافقتك فيُطبَّق معها. الموافقة الآن مربوطة بمحتواها.
- الإلغاء لم يكن يقطع اتصالاً عالقاً بالمزود.
- انهيار نادر عند قراءة قائمة تتغير في اللحظة نفسها. كان موجوداً في نسخة ورشة المستقلة السابقة أيضاً.
- طلب الوكيل تشغيل التطبيق أثناء بناء بدأته أنت كان سيلغي بناءك.
- ملفان من ورشة (هذا التقرير وملف APK تحتاجه الاختبارات) لم يدخلا المستودع في التسليم الأول، بسبب قواعد `.gitignore` الأصلية.
- إذا قتل أندرويد التطبيق أثناء مهمة، لم تكن تُستأنف عند فتحه. كشفه الهاتف الافتراضي.
- أيقونات شريط الحالة كانت بيضاء على خلفية بيضاء، والمساحة الفارغة كانت تظهر صفراً.
- وكيل كان يستطيع استدعاء مهمة Gradle للنشر. أصبحت مهام النشر والرفع والتثبيت مرفوضة في الكود.

## المخرجات الخام

```
PASS ArtifactTest             apkGoesFromUnsignedToSigned (820 ms)
PASS ArtifactTest             auditCatchesBlockingProblems (26 ms)
PASS ArtifactTest             backupRoundTripAndTamper (66 ms)
PASS ArtifactTest             bundleIsSignedVerifiedAndAudited (474 ms)
PASS ArtifactTest             createdKeystoreIsReadableByKeytool (575 ms)
PASS ArtifactTest             legacyJksFromKeytoolIsImported (578 ms)
PASS ArtifactTest             nativeLibraryAlignmentInApk (2 ms)
PASS CoreTest                 applyDetectsConflictsAndIsRepeatable (3 ms)
PASS CoreTest                 diagnosticsFromRealToolFormats (15 ms)
PASS CoreTest                 diffIsAcceptedByPatch (334 ms)
PASS CoreTest                 jsonRoundTrip (2 ms)
PASS CoreTest                 secretsAreFoundAndHidden (11 ms)
PASS CoreTest                 workspaceStaysInsideTheProject (6 ms)
PASS IdeIntegrationTest       agentsLaunchTheAppAndReadItsLogRedacted (87 ms)
PASS IdeIntegrationTest       buildPlanFollowsTheSelectedFlavor (4 ms)
PASS IdeIntegrationTest       projectClosingDuringVerificationIsNotAFailure (27 ms)
PASS IdeIntegrationTest       runWaitsForTheProjectToOpenInsteadOfFinishingUnverified (44 ms)
PASS IdeIntegrationTest       sdkPlatformIsVerifiedAndInstalled (205 ms)
PASS IdeIntegrationTest       testReportsComeFromARealGradleRun (1370 ms)
PASS IdeIntegrationTest       unsavedEditorTextIsNeverOverwritten (47 ms)
PASS ProjectImporterTest      addressesPeopleActuallyPaste (1 ms)
PASS ProjectImporterTest      hostileOrBrokenArchivesLeaveNothing (2 ms)
PASS ProjectImporterTest      unpacksAndDescribesAProject (4 ms)
PASS ProvidersTest            anthropicTurnKeepsThinkingBlocks (63 ms)
PASS ProvidersTest            cancelInterruptsABlockedRead (405 ms)
PASS ProvidersTest            cutOffArgumentsAreFlagged (12 ms)
PASS ProvidersTest            errorsAreClassified (68 ms)
PASS ProvidersTest            geminiTurnReturnsThoughtSignature (56 ms)
PASS ProvidersTest            historySurvivesSwitchingProviders (4 ms)
PASS ProvidersTest            openAiTurn (52 ms)
PASS SupervisorTest           aRunThatKeepsKillingTheProcessIsNotRestartedForever
PASS SupervisorTest           approvalDoesNotCoverLaterEdits (43 ms)
PASS SupervisorTest           cancellingStopsGradle (4337 ms)
PASS SupervisorTest           offlineAndBudgetAndConsentStopTheRun (40 ms)
PASS SupervisorTest           parallelAgentsCannotEditTheSameFile (1218 ms)
PASS SupervisorTest           pauseKeepsWorkAndCancelEndsIt (941 ms)
PASS SupervisorTest           repairLoopRollsBackUselessFixThenSucceeds (2658 ms)
PASS SupervisorTest           repairLoopStopsAtItsLimitAndReportsFailure (2538 ms)
PASS SupervisorTest           reviewGateHoldsUntilTheUserDecides (45 ms)
PASS SupervisorTest           rulesAreEnforcedByCodeNotByPrompt (56 ms)
PASS SupervisorTest           runSurvivesKillMinusNine (1869 ms)
PASS SupervisorTest           safeModeStillStopsForBuildScripts (24 ms)
PASS SupervisorTest           transientErrorsRetryAndPermanentOnesStop (2058 ms)

43 passed, 0 failed, 0 skipped
```

```
WarshaBuildExecutorTest (JUnit version 4.13.2)
OK (9 tests)
```
