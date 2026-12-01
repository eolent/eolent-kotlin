// A published Eolent library: explicit API mode, so every public declaration is a deliberate choice.
plugins {
    id("eolent.kotlin-base")
    `java-library`
}

kotlin { explicitApi() }

java { withSourcesJar() }
