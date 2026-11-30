// SPDX-License-Identifier: GPL-3.0-or-later
package com.plasticbuild.ripple

import androidx.annotation.Keep

@Keep
internal object LocalScenarioNative : ScenarioPort {
    val available: Boolean = try { System.loadLibrary("ripple_core"); abi() == 1 }
        catch (_: LinkageError) { false } catch (_: SecurityException) { false }
    external fun abi(): Int
    external override fun open(question: String, source: String, agents: Int, rounds: Int, contextTokens: Int): Long
    external override fun query(id: Long, field: Int): Int
    external override fun read(id: Long, kind: Int): String?
    external override fun accept(id: Long, sequence: Int, reply: String): Int
    external override fun close(id: Long): Int
}
