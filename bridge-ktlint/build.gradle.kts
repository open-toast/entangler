plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    compileOnly(libs.ktlint.cliRulesetCore)
    compileOnly(libs.ktlint.ruleEngine)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.ktlint.cliRulesetCore)
    testImplementation(libs.ktlint.ruleEngine)

    testRuntimeOnly(libs.ktlint.rulesetStandard)
    testRuntimeOnly(libs.slf4j.nop)
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED")
}
