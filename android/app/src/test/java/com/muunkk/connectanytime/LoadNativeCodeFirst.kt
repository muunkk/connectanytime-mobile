package com.muunkk.connectanytime

import org.robolectric.nativeruntime.DefaultNativeRuntimeLoader
import org.robolectric.pluginapi.TestEnvironmentLifecyclePlugin

/**
 * Loads Robolectric's native code on the test thread, before each test's app is created. Found through META-INF/services.
 *
 * The app starts WorkManager in the background, and its database would otherwise be the first thing to load that code on
 * SDKs below 35. If a test on another SDK starts meanwhile, both loads open the same file and one fails for good.
 * Robolectric already loads it at this point on SDK 35 and later.
 */
class LoadNativeCodeFirst : TestEnvironmentLifecyclePlugin {
    override fun onSetupApplicationState() = DefaultNativeRuntimeLoader.injectAndLoad()
}
