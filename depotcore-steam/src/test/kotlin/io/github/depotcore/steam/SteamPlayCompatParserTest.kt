package io.github.depotcore.steam

import `in`.dragonbra.javasteam.types.KeyValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SteamPlayCompatParserTest {
    @Test
    fun parsesRealValveAppCompatConfigsAndFiltersDesktopOnlyEnv() {
        val root = KeyValue("appinfo").apply {
            children += KeyValue("appid", "891390")
            children += KeyValue("extended").apply {
                children += KeyValue("app_mappings").apply {
                    children += KeyValue("367520").apply {
                        children += KeyValue("appid", "367520")
                        children += KeyValue("tool", "proton-stable")
                        children += KeyValue("config", "none")
                    }
                }
                children += KeyValue("app_compat_configs").apply {
                    children += KeyValue("2630").apply {
                        children += KeyValue("appid", "2630")
                        children += KeyValue("config", "noesync,nofsync")
                        children += KeyValue("comment", "Call of Duty 2")
                    }
                    children += KeyValue("3590").apply {
                        children += KeyValue("appid", "3590")
                        children += KeyValue("config", "cmdlineappend:-changedir")
                        children += KeyValue("comment", "Plants vs. Zombies GOTY Edition")
                    }
                    children += KeyValue("368340").apply {
                        children += KeyValue("appid", "368340")
                        children += KeyValue("environment", "DXVK_HDR=0")
                        children += KeyValue("comment", "CrossCode")
                    }
                    children += KeyValue("985890").apply {
                        children += KeyValue("appid", "985890")
                        children += KeyValue("config", "nowritewatch")
                        children += KeyValue("comment", "Streets of Rage 4")
                    }
                    children += KeyValue("1190460").apply {
                        children += KeyValue("appid", "1190460")
                        children += KeyValue("config", "seccomp,vkd3dfl12")
                        children += KeyValue("comment", "DEATH STRANDING")
                    }
                    children += KeyValue("1944430").apply {
                        children += KeyValue("appid", "1944430")
                        children +=
                            KeyValue("environment", "LD_LIBRARY_PATH=/usr/lib/steamos/mesa/lib:\$LD_LIBRARY_PATH")
                        children += KeyValue("comment", "Amnesia: The Bunker")
                    }
                    children += KeyValue("3764200").apply {
                        children += KeyValue("appid", "3764200")
                        children += KeyValue("environment", "VKD3D_CONFIG=transfer_queue:RADV_PERFTEST=transfer_queue")
                        children += KeyValue("comment", "resident evil requiem")
                    }
                }
            }
        }

        val parsed = SteamPlayCompatParser.parseManifest(root)
        // app_mappings "none" and SteamOS-only LD_LIBRARY_PATH must be excluded.
        assertNull(parsed[367520])
        assertNull(parsed[1944430])

        val cod2 = parsed.getValue(2630)
        assertEquals("1", cod2.env["PROTON_NO_FSYNC"])
        assertEquals("0", cod2.env["WINEFSYNC"])

        val pvz = parsed.getValue(3590)
        assertEquals(listOf("-changedir"), pvz.args)

        val crosscode = parsed.getValue(368340)
        assertEquals("0", crosscode.env["DXVK_HDR"])

        val sor4 = parsed.getValue(985890)
        assertEquals("1", sor4.env["WINE_DISABLE_WRITE_WATCH"])

        val ds = parsed.getValue(1190460)
        assertEquals("12_0", ds.env["VKD3D_FEATURE_LEVEL"])

        val re = parsed.getValue(3764200)
        assertEquals("transfer_queue", re.env["VKD3D_CONFIG"])
        assertTrue("RADV_PERFTEST" !in re.env)
    }
}
