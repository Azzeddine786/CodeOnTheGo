plugins {
	alias(libs.plugins.android.library)
}

android {
	namespace = "dev.warsha.ui"

	// Everything is merged into the IDE's own resources, where names like "cancel" already exist and would
	// silently replace ours.
	resourcePrefix = "warsha_"
}

dependencies {
	api(projects.warsha.engine)

	implementation(libs.androidx.appcompat)
	implementation(libs.androidx.work)
	implementation(libs.google.material)
}
