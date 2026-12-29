package net.dontdrinkandroot.acpagent.tools

/** Whole-second budgets read as seconds; anything finer (tests) as milliseconds. */
internal fun durationText(millis: Long): String =
    if (millis % 1000L == 0L) "${millis / 1000L} s" else "$millis ms"
