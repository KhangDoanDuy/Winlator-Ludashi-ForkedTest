package com.winlator.cmod.steam

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.json.JSONObject
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], shadows = [com.winlator.cmod.container.AudioDriverMigrationTest.GpuShadow::class])
class SteamStorageTest {
    @Test fun changingDefaultKeepsInstalledAndPausedGamesAtTheirOriginalLocation() {
        val context = RuntimeEnvironment.getApplication()
        val first = File(context.cacheDir, "library-one").apply { mkdirs() }
        SteamStorage.setRoot(context, first)
        assertEquals(first.canonicalFile, SteamStorage.root(context))
        val dir = SteamStorage.download(context, 701, "Game One")
        File(dir, "save.dat").writeText("keep")
        val record = SteamStorage.record(JSONObject("""{"config":{"installdir":"Game One"}}"""), dir)
        val second = File(context.cacheDir, "library-two")
        SteamStorage.setRoot(context, second)
        assertEquals(second.canonicalFile, SteamStorage.root(context))
        assertEquals(dir, SteamStorage.directory(context, record))
        assertEquals(dir, SteamStorage.download(context, 701, "Game One"))
        assertEquals(File(second, "New Game").canonicalFile, SteamStorage.download(context, 702, "New Game"))
        assertEquals("keep", File(dir, "save.dat").readText())
    }
    @Test fun legacyPartialDownloadKeepsItsChunksAfterChangingDefault() {
        val context = RuntimeEnvironment.getApplication()
        val partial = File(context.filesDir, "steam-library/common/Partial").apply { mkdirs() }
        File(partial, "chunk.bin").writeText("verified chunk")
        SteamStorage.setRoot(context, File(context.cacheDir, "new-default"))
        assertEquals(partial.canonicalFile, SteamStorage.download(context, 704, "Partial"))
        assertEquals("verified chunk", File(partial, "chunk.bin").readText())
    }
    @Test fun importsInstalledGamesFromSteamLibraryManifestsWithoutReimportingRecords() {
        val context = RuntimeEnvironment.getApplication()
        val steamApps = File(context.cacheDir, "import-library/steamapps").apply { mkdirs() }
        val common = File(steamApps, "common").apply { mkdirs() }
        val game = File(common, "Imported Game").apply { mkdirs() }
        File(steamApps, "appmanifest_706.acf").writeText(
            "\"AppState\"\n{\n\"appid\" \"706\"\n\"installdir\" \"Imported Game\"\n}\n"
        )
        val appInfo: (Int) -> JSONObject = { id ->
            assertEquals(706, id)
            JSONObject("""{"common":{"name":"Imported Game","type":"game"},"config":{"installdir":"Imported Game"}}""")
        }

        val first = SteamStorage.scanExistingInstalls(context, File(steamApps.parentFile, "steamapps"), appInfo)

        assertEquals(1, first.imported)
        assertEquals(game.canonicalFile, SteamStorage.directory(context, SteamGames.info(context, 706)))
        val second = SteamStorage.scanExistingInstalls(context, steamApps, { error("Existing records must not refetch app metadata") })
        assertEquals(0, second.imported)
        assertEquals(1, second.skipped)
    }
    @Test fun importingDlcMarksItsParentDepotAndRescanningDoesNotDuplicateIt() {
        val context = RuntimeEnvironment.getApplication()
        val steamApps = File(context.cacheDir, "dlc-import-library/steamapps").apply { mkdirs() }
        val common = File(steamApps, "common").apply { mkdirs() }
        val parentGame = File(common, "Parent Game").apply { mkdirs() }
        val dlcGame = File(common, "DLC Content").apply { mkdirs() }
        File(steamApps, "appmanifest_708.acf").writeText(
            "\"AppState\"\n{\n\"appid\" \"708\"\n\"installdir\" \"Parent Game\"\n}\n"
        )
        File(steamApps, "appmanifest_709.acf").writeText(
            "\"AppState\"\n{\n\"appid\" \"709\"\n\"installdir\" \"DLC Content\"\n}\n"
        )
        val appInfo: (Int) -> JSONObject = { id ->
            when (id) {
                708 -> JSONObject("""{"common":{"name":"Parent Game","type":"game"},"config":{"installdir":"Parent Game"},
                    "depots":{"1808":{"dlcappid":"709"}}}""")
                709 -> JSONObject("""{"common":{"name":"DLC Content","type":"dlc","parent":"708"},
                    "config":{"installdir":"DLC Content"}}""")
                else -> error("Unexpected Steam app ID $id")
            }
        }

        val first = SteamStorage.scanExistingInstalls(context, steamApps.parentFile, appInfo)
        val parentRecord = SteamGames.info(context, 708)

        assertEquals(2, first.imported)
        assertEquals(parentGame.canonicalFile, SteamStorage.directory(context, parentRecord))
        assertEquals(dlcGame.canonicalFile, SteamGames.directory(context, 709))
        assertEquals(setOf(709), SteamCatalog.installedDlcIds(parentRecord))
        assertEquals("1808:0:0", parentRecord.getString("ludashiInstalledDepots"))

        val second = SteamStorage.scanExistingInstalls(context, steamApps, { error("Existing records must not refetch app metadata") })
        assertEquals(0, second.imported)
        assertEquals(setOf(709), SteamCatalog.installedDlcIds(SteamGames.info(context, 708)))
    }
    @Test fun importingDlcWithoutItsParentDoesNotCreateAParentRecordForTheDlcFolder() {
        val context = RuntimeEnvironment.getApplication()
        val steamApps = File(context.cacheDir, "orphan-dlc-library/steamapps").apply { mkdirs() }
        val common = File(steamApps, "common").apply { mkdirs() }
        File(common, "DLC Content").mkdirs()
        File(steamApps, "appmanifest_710.acf").writeText(
            "\"AppState\"\n{\n\"appid\" \"710\"\n\"installdir\" \"DLC Content\"\n}\n"
        )

        val result = SteamStorage.scanExistingInstalls(context, steamApps, {
            JSONObject("""{"common":{"name":"DLC Content","type":"dlc","parent":"711"},
                "config":{"installdir":"DLC Content"}}""")
        })

        assertEquals(1, result.imported)
        assertTrue(File(context.filesDir, "steam-library/710.json").isFile)
        assertFalse(File(context.filesDir, "steam-library/711.json").exists())
    }
    @Test fun scannerRejectsManifestPathsOutsideSteamLibrary() {
        val context = RuntimeEnvironment.getApplication()
        val steamApps = File(context.cacheDir, "unsafe-library/steamapps").apply { mkdirs() }
        File(steamApps, "common").mkdirs()
        File(steamApps, "appmanifest_707.acf").writeText(
            "\"AppState\"\n{\n\"appid\" \"707\"\n\"installdir\" \"../outside\"\n}\n"
        )

        val result = SteamStorage.scanExistingInstalls(context, steamApps.parentFile, { error("Invalid paths must be rejected before metadata lookup") })

        assertEquals(0, result.imported)
        assertEquals(1, result.skipped)
        assertFalse(File(context.filesDir, "steam-library/707.json").exists())
    }
    @Test fun uninstallUsesRecordedExternalLocationAndPreservesLibrarySiblings() {
        val context = RuntimeEnvironment.getApplication()
        SteamStorage.setRoot(context, File(context.cacheDir, "uninstall-external"))
        val game = SteamStorage.download(context, 705, "Remove Me")
        File(game, "game.exe").writeText("exe")
        val sibling = File(game.parentFile, "keep.dat").apply { writeText("keep") }
        val metadata = File(context.filesDir, "steam-library/705.json").apply { parentFile!!.mkdirs() }
        metadata.writeText(SteamStorage.record(JSONObject("""{"config":{"installdir":"Remove Me"}}"""), game).toString())
        SteamStorage.setRoot(context, null)
        SteamGames.uninstall(context, 705)
        assertFalse(game.exists())
        assertFalse(metadata.exists())
        assertEquals("keep", sibling.readText())
    }
    @Test fun rejectsTraversalAndRelativeCustomRoots() {
        val context = RuntimeEnvironment.getApplication()
        assertThrows(IllegalArgumentException::class.java) { SteamStorage.setRoot(context, File("relative")) }
        assertThrows(IllegalArgumentException::class.java) { SteamStorage.download(context, 703, "../outside") }
    }
    @Test fun legacyGamesRemainInThePrivateLibraryAfterChoosingExternalFolder() {
        val context = RuntimeEnvironment.getApplication()
        SteamStorage.setRoot(context, File(context.cacheDir, "external"))
        assertEquals(File(context.filesDir, "steam-library/common/Legacy").canonicalFile,
            SteamStorage.directory(context, JSONObject("""{"config":{"installdir":"Legacy"}}""")))
    }
    @Test fun seedingNeverRelocksLocalAchievementsOrReplacesTheirEarnedTime() {
        val local = JSONObject("""{"LOCAL":{"earned":true,"earned_time":10},"BOTH":{"earned":1,"earned_time":20}}""")
        fun a(key: String, earned: Boolean) = SteamUserData.Achievement(key, key, "", earned, 30, "")
        SteamAchievements.mergeEarned(local, listOf(a("LOCAL", false), a("BOTH", true), a("REMOTE", true)))
        assertTrue(local.getJSONObject("LOCAL").getBoolean("earned"))
        assertEquals(20, local.getJSONObject("BOTH").getInt("earned_time"))
        assertEquals(30, local.getJSONObject("REMOTE").getInt("earned_time"))
    }
    @Test fun friendIdsStay64BitAndMissingNamesDoNotExposeAccountIds() {
        val f = SteamSocial.friend(JSONObject("""{"sid":"76561198000000001","name":"Nick","state":1,"app":440}"""))!!
        assertEquals(76561198000000001L, f.id)
        assertEquals("Nick", f.name)
        assertNull(SteamSocial.friend(JSONObject("""{"sid":"0"}""")))
    }
    @Test fun cachedSelfAndOtherRequestedPersonasAreNotDisplayedAsFriends() {
        val people = org.json.JSONArray("""[{"sid":"76561198000000001","name":"Self"},{"sid":"76561198000000002","name":"Friend"},{"sid":"76561198000000003","name":"Other"}]""")
        assertEquals(listOf("Friend"), SteamSocial.roster(people, setOf(76561198000000002L)).map { it.name })
    }

}
