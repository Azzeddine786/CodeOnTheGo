package dev.warsha.engine.release

import dev.warsha.engine.artifact.ArtifactInfo
import dev.warsha.engine.artifact.ArtifactType
import dev.warsha.engine.artifact.SigningStatus

enum class CheckStatus { PASSED, WARNING, FAILED, UNVERIFIED }

data class Check(val id: String, val status: CheckStatus, val detail: String, val action: String? = null)

/** Store rules change every year, so the threshold is data the user can update, not a constant buried in a check. */
data class PlayPolicy(val minTargetSdk: Int = 36, val asOf: String = "2026-08-31")

data class ReleaseReport(val artifact: ArtifactInfo, val checks: List<Check>, val policy: PlayPolicy) {
	/** Ready only when nothing failed and nothing is left unverified. */
	val ready: Boolean get() = checks.none { it.status == CheckStatus.FAILED || it.status == CheckStatus.UNVERIFIED }

	fun of(status: CheckStatus) = checks.filter { it.status == status }

	fun toMarkdown(): String = buildString {
		appendLine("# Google Play Release Readiness Report")
		appendLine()
		appendLine("**${if (ready) "READY" else "NOT READY"}** - ${artifact.file.name}")
		appendLine()
		appendLine("| Field | Value |")
		appendLine("|---|---|")
		appendLine("| Package | ${artifact.packageName} |")
		appendLine("| Version | ${artifact.versionName ?: "?"} (${artifact.versionCode ?: "?"}) |")
		appendLine("| Min / Target SDK | ${artifact.minSdk ?: "?"} / ${artifact.targetSdk ?: "?"} |")
		appendLine("| Signing | ${artifact.signingStatus} |")
		appendLine("| Size | ${artifact.sizeBytes} bytes |")
		appendLine("| Policy date | ${policy.asOf} |")
		for (s in listOf(CheckStatus.FAILED, CheckStatus.UNVERIFIED, CheckStatus.WARNING, CheckStatus.PASSED)) {
			val list = of(s)
			if (list.isEmpty()) continue
			appendLine()
			appendLine("## $s (${list.size})")
			for (c in list) {
				appendLine("- **${c.id}**: ${c.detail}")
				c.action?.let { appendLine("  - Required action: $it") }
			}
		}
	}
}

object ReleaseAudit {
	/** Things only the developer can confirm in Play Console; they block readiness until confirmed. */
	val MANUAL_CHECKS = linkedMapOf(
		"privacy-policy" to "Privacy policy URL is published and set in Play Console",
		"data-safety" to "Data safety form matches what the app and its SDKs collect",
		"content-rating" to "Content rating questionnaire is completed",
		"tested-on-device" to "This exact release build was installed and tested on a device",
	)

	private val DECLARED_PERMISSIONS = mapOf(
		"android.permission.READ_SMS" to "SMS/Call Log declaration",
		"android.permission.RECEIVE_SMS" to "SMS/Call Log declaration",
		"android.permission.SEND_SMS" to "SMS/Call Log declaration",
		"android.permission.READ_CALL_LOG" to "SMS/Call Log declaration",
		"android.permission.ACCESS_BACKGROUND_LOCATION" to "background location declaration",
		"android.permission.MANAGE_EXTERNAL_STORAGE" to "all-files access declaration",
		"android.permission.QUERY_ALL_PACKAGES" to "package visibility declaration",
		"android.permission.REQUEST_INSTALL_PACKAGES" to "install-packages declaration",
		"android.permission.READ_MEDIA_IMAGES" to "photo and video permissions declaration",
		"android.permission.READ_MEDIA_VIDEO" to "photo and video permissions declaration",
		"android.permission.USE_FULL_SCREEN_INTENT" to "full-screen intent declaration",
		"android.permission.BIND_ACCESSIBILITY_SERVICE" to "accessibility API declaration",
		"com.google.android.gms.permission.AD_ID" to "advertising ID declaration",
	)

	fun run(
		info: ArtifactInfo,
		policy: PlayPolicy = PlayPolicy(),
		lastPublishedVersionCode: Long? = null,
		confirmed: Set<String> = emptySet(),
	): ReleaseReport {
		val c = ArrayList<Check>()
		fun add(id: String, ok: Boolean, good: String, bad: String, action: String, whenBad: CheckStatus = CheckStatus.FAILED) {
			c.add(if (ok) Check(id, CheckStatus.PASSED, good) else Check(id, whenBad, bad, action))
		}

		add("format", info.type == ArtifactType.AAB, "Android App Bundle", "APK: Google Play requires an app bundle for new apps", "Build a release AAB (bundleRelease)")
		when (info.signingStatus) {
			SigningStatus.SIGNED -> c.add(Check("signature", CheckStatus.PASSED, "Valid (${info.signature.schemes.joinToString()})"))
			SigningStatus.UNSIGNED -> c.add(Check("signature", CheckStatus.FAILED, "Not signed", "Sign with the upload key"))
			SigningStatus.DEBUG_SIGNED -> c.add(Check("signature", CheckStatus.FAILED, "Signed with the Android debug certificate", "Sign with the upload key"))
			SigningStatus.INVALID -> c.add(Check("signature", CheckStatus.FAILED, info.signature.problems.firstOrNull() ?: "Signature does not verify", "Rebuild and sign again"))
		}
		add("debuggable", !info.debuggable && !info.testOnly, "Release build", "debuggable or testOnly is set", "Build the release variant")

		val target = info.targetSdk
		add(
			"target-sdk", target != null && target >= policy.minTargetSdk, "targetSdk $target",
			"targetSdk ${target ?: "missing"} is below ${policy.minTargetSdk} (rule in force since ${policy.asOf})", "Raise targetSdk to ${policy.minTargetSdk}",
		)

		val vc = info.versionCode
		when {
			vc == null || vc <= 0 -> c.add(Check("version-code", CheckStatus.FAILED, "Missing versionCode", "Set versionCode"))
			lastPublishedVersionCode == null -> c.add(Check("version-code", CheckStatus.UNVERIFIED, "versionCode $vc; last published code is unknown", "Enter the last published versionCode, or 0 for a new app"))
			else -> add("version-code", vc > lastPublishedVersionCode, "$vc > $lastPublishedVersionCode", "$vc is not higher than published $lastPublishedVersionCode", "Increase versionCode")
		}
		add("version-name", !info.versionName.isNullOrBlank(), info.versionName.orEmpty(), "Missing versionName", "Set versionName")

		val abis = info.nativeLibs.map { it.abi }.toSet()
		if (abis.isNotEmpty()) {
			val missing64 = ("armeabi-v7a" in abis && "arm64-v8a" !in abis) || ("x86" in abis && "x86_64" !in abis)
			add("64-bit", !missing64, abis.joinToString(), "32-bit native libraries without 64-bit counterparts", "Add arm64-v8a / x86_64 builds")
			val bad = info.nativeLibs.filter { it.is64Bit && !it.supports16k }
			add(
				"16kb-pages", bad.isEmpty(), "All 64-bit libraries support 16 KB pages",
				"Not 16 KB compatible: ${bad.joinToString { it.path }}", "Update these SDKs or rebuild with 16 KB alignment",
			)
		} else c.add(Check("native-libs", CheckStatus.PASSED, "No native libraries"))

		if (target != null && target >= 31) {
			val implicit = info.components.filter { it.hasIntentFilter && it.exported == null && it.kind != "provider" }
			add("exported", implicit.isEmpty(), "android:exported is explicit", "Missing android:exported: ${implicit.joinToString { it.name }}", "Set android:exported on each component")
		}
		val open = info.components.filter { it.exported == true && it.permission == null && !it.hasIntentFilter }
		add("exported-surface", open.isEmpty(), "No unprotected exported components without a filter", "Exported without permission: ${open.joinToString { it.name }}", "Set exported=false or require a permission", CheckStatus.WARNING)

		if (target != null && target >= 34 && "android.permission.FOREGROUND_SERVICE" in info.permissions) {
			val typed = info.components.any { it.kind == "service" && it.foregroundServiceType != null }
			add("foreground-service", typed, "Foreground service type declared", "FOREGROUND_SERVICE without any foregroundServiceType", "Declare the type and its permission, then fill the Play Console form")
		}
		add("cleartext", info.cleartextTraffic != true, "Cleartext traffic is not enabled", "usesCleartextTraffic=true", "Use HTTPS or restrict cleartext to named domains", CheckStatus.WARNING)
		add("backup", !info.allowBackup, "Backup disabled", "allowBackup is on", "Exclude tokens and private data with backup rules", CheckStatus.WARNING)

		val sensitive = info.permissions.filter { it in DECLARED_PERMISSIONS }
		add("permissions", sensitive.isEmpty(), "${info.permissions.size} permissions, none need a declaration",
			sensitive.joinToString { "${it.substringAfterLast('.')} (${DECLARED_PERMISSIONS[it]})" }, "Complete each declaration or remove the permission", CheckStatus.WARNING)

		for ((id, text) in MANUAL_CHECKS) {
			c.add(if (id in confirmed) Check(id, CheckStatus.PASSED, "Confirmed by developer") else Check(id, CheckStatus.UNVERIFIED, "Cannot be checked from the file", text))
		}
		return ReleaseReport(info, c, policy)
	}
}
