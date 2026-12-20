package io.legado.buildlogic

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.instrumentation.FramesComputationMode
import com.android.build.api.instrumentation.InstrumentationScope
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("com.android.application")

        configureAndroidJvm21Toolchain()

        extensions.configure<ApplicationAndroidComponentsExtension> {
            onVariants(selector().all()) { variant ->
                variant.instrumentation.transformClassesWith(
                    ComposeWordBoundaryFix::class.java,
                    InstrumentationScope.ALL,
                ) {}
                variant.instrumentation.transformClassesWith(
                    CronetLibraryLoaderFix::class.java,
                    InstrumentationScope.ALL,
                ) {}
                variant.instrumentation.setAsmFramesComputationMode(
                    FramesComputationMode.COMPUTE_FRAMES_FOR_INSTRUMENTED_METHODS
                )
            }
        }

        extensions.configure<ApplicationExtension> {
            compileSdk {
                version = release(37) {
                    minorApiLevel = 1
                }
            }
            defaultConfig {
                minSdk = 24
                targetSdk = 37
            }
            compileOptions {
                configureJavaCompat21()
            }
        }
    }
}
