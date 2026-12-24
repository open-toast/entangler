plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    compileOnly(libs.ktlint.cliRulesetCore)
    compileOnly(libs.ktlint.ruleEngine)
}
