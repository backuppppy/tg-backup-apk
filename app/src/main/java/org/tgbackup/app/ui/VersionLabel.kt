package org.tgbackup.app.ui

/** "גרסה 2.2.37 · בנייה 95": the version and the CI run number; a local build (0) says "בנייה מקומית". */
fun versionLabel(name: String, build: Int): String =
    "גרסה $name · " + if (build > 0) "בנייה $build" else "בנייה מקומית"
