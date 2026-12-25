val lintConfig = LintKotlinConfig.standard(catalog.version("ktlint"))

lintKotlin(
    lintConfig.copy(
        kotlinTargets = lintConfig.kotlinTargets + listOf("buildSrc/**/*.kt", "bridge-protocol/src/**/*.kt", "bridge-shared/src/**/*.kt"),
        kotlinGradleTargets = lintConfig.kotlinGradleTargets + "buildSrc/**/*.kts"
    )
)
lintVersionCatalog("gradle/libs.versions.toml")
