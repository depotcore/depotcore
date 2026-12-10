package io.github.depotcore.steam

import `in`.dragonbra.javasteam.types.KeyValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SteamPlayCompatParserTest {
    @Test
    fun parsesAppMappingsFlagsAndCmdlineAppend() {
        val root = KeyValue("891390").apply {
            children += KeyValue("app_mappings").apply {
                children += KeyValue("12345").apply {
                    children += KeyValue("config", "wined3d, nofsync, heapdelayfree, cmdlineappend:-dx11")
                }
                children += KeyValue("67890").apply {
                    children += KeyValue("compat_config", "noforcelgadd;oldglstr;unknown_future_flag")
                }
                children += KeyValue("99999").apply {
                    children += KeyValue("config", "only_unknown_flag")
                }
            }
        }

        val parsed = SteamPlayCompatParser.parseManifest(root)
        assertEquals(2, parsed.size)

        val r1 = parsed.getValue(12345)
        assertEquals("1", r1.env["PROTON_USE_WINED3D"])
        assertEquals("1", r1.env["PROTON_NO_FSYNC"])
        assertEquals("0", r1.env["WINEFSYNC"])
        assertEquals("1", r1.env["WINE_HEAP_DELAY_FREE"])
        assertEquals(listOf("-dx11"), r1.args)

        val r2 = parsed.getValue(67890)
        assertEquals("0", r2.env["WINE_LARGE_ADDRESS_AWARE"])
        assertEquals("2003", r2.env["MESA_EXTENSION_MAX_YEAR"])
        assertEquals(emptyList<String>(), r2.args)

        assertNull(parsed[99999])
    }
}
