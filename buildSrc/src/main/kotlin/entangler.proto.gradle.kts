generateProtobuf()
lintProtobuf(LintProtobufConfig(bufVersion = catalog.version("buf"), bufConfigDependency = catalog.library("shared-bufConfig")))
