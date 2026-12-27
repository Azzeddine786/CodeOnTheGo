plugins {
	id("java-library")
	alias(libs.plugins.kotlin.jvm)
}

description = "Warsha agents, signing, artifact inspection and release checks. Plain JVM: no Android, no dependency on the IDE."

dependencies {
	// Google's signing library, the one behind apksigner. Versioned with AGP, which already ships it.
	implementation(libs.apksig)

	testImplementation(libs.tests.junit)
}
