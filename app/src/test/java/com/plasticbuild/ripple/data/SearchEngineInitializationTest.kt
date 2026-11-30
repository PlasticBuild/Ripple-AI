package com.plasticbuild.ripple.data

import org.junit.Assert.*
import org.junit.Test

/** Every case gets fresh production classes, independent of test-suite initialization order. */
class SearchEngineInitializationTest {
    private val typeName = "com.plasticbuild.ripple.data.SearchEngine"
    private val expected = listOf("Local AI", "Brave AI", "Lumo", "Google", "Duck.ai")

    @Test fun touchingAnyEngineFirstCannotCacheAnUninitializedSingleton() {
        listOf("LocalAI", "Lumo", "Google", "TinEye", "Bing", "AskBrave", "DuckAi").forEach { first ->
            val loader = isolatedLoader()
            val firstClass = Class.forName("$typeName\$$first", true, loader)
            val firstInstance = firstClass.getField("INSTANCE").get(null)
            assertNotNull(firstInstance)
            verifyRegistry(loader)
        }
    }

    @Test fun companionFirstInitializationKeepsStableRegistryAndLookupIdentity() {
        verifyRegistry(isolatedLoader())
    }

    private fun verifyRegistry(loader: ClassLoader) {
        val base = Class.forName(typeName, true, loader)
        val companion = base.getField("Companion").get(null)
        val valuesMethod = companion.javaClass.getMethod("values")
        val values = valuesMethod.invoke(companion) as List<*>
        assertEquals(expected.size, values.size)
        assertFalse("No partially initialized object may enter the cached list", values.any { it == null })
        val names = values.map { base.getMethod("getName").invoke(it) as String }
        assertEquals(expected, names)
        assertSame("The registry is cached after safe initialization", values, valuesMethod.invoke(companion))
        val lookup = companion.javaClass.getMethod("fromName", String::class.java)
        names.forEachIndexed { index, name -> assertSame(values[index], lookup.invoke(companion, name)) }
        assertNull(lookup.invoke(companion, "unknown"))
    }

    private fun isolatedLoader(): ClassLoader = object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name != typeName && !name.startsWith("$typeName\$")) return super.loadClass(name, resolve)
            synchronized(this) {
                val loaded = findLoadedClass(name) ?: run {
                    val resource = name.replace('.', '/') + ".class"
                    val bytes = requireNotNull(parent.getResourceAsStream(resource)) { "Missing $resource" }.use { it.readBytes() }
                    defineClass(name, bytes, 0, bytes.size)
                }
                if (resolve) resolveClass(loaded)
                return loaded
            }
        }
    }
}
