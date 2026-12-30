# 等价 Groovy 构建脚本

本目录的 3 个文件与工程根目录的 Kotlin DSL 脚本（`settings.gradle.kts`、`build.gradle.kts`、`app/build.gradle.kts`）内容等价，用于在没有 Kotlin DSL accessor 生成条件的构建环境里完成打包。

用法：把 3 个文件分别覆盖到对应位置，并删除同名 `.kts` 文件，再执行 `./gradlew assembleRelease`。

本次交付的 APK 即用这套脚本构建。
