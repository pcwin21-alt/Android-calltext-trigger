// 루트 빌드 스크립트: 플러그인 버전만 선언하고 모듈에는 적용하지 않는다.
plugins {
    id("com.android.application") version "8.13.0" apply false
    id("org.jetbrains.kotlin.android") version "2.2.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.20" apply false
}
