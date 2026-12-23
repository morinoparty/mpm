package party.morino.mpm.application.plugin

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import party.morino.mpm.MpmTest
import party.morino.mpm.api.application.plugin.PluginInfoService
import party.morino.mpm.api.application.plugin.PluginLifecycleService
import party.morino.mpm.api.application.plugin.PluginUpdateService
import party.morino.mpm.api.domain.config.PluginDirectory
import party.morino.mpm.api.domain.downloader.DownloaderRepository
import party.morino.mpm.api.domain.downloader.model.RepositoryType
import party.morino.mpm.api.domain.downloader.model.UrlData
import party.morino.mpm.api.domain.downloader.model.VersionData
import party.morino.mpm.api.domain.plugin.model.PluginName
import party.morino.mpm.api.domain.plugin.model.VersionSpecifier
import party.morino.mpm.api.domain.plugin.service.PluginMetadataManager
import party.morino.mpm.api.domain.repository.PluginRepositorySource
import party.morino.mpm.api.domain.repository.RepositoryConfig
import party.morino.mpm.api.domain.repository.RepositoryFile
import party.morino.mpm.api.domain.repository.RepositoryManager
import java.io.File

/**
 * 入っているバージョンのまま、固定と latest（追従）を行き来できることのテスト
 */
@ExtendWith(MpmTest::class)
@DisplayName("switchVersion changes only the requirement when the version is already installed")
class SwitchRequirementTest : KoinComponent {
    /** 最新は v2.0.0。ダウンロードは必ず失敗する */
    private class NoDownload : DownloaderRepository {
        private val versions = listOf("v2.0.0", "v1.0.0").map { VersionData(it, it) }

        override fun getRepositoryType(url: String): RepositoryType? = RepositoryType.GITHUB

        override fun getUrlData(url: String): UrlData? = null

        override suspend fun getLatestVersion(urlData: UrlData): VersionData = versions.first()

        override suspend fun getVersionByName(
            urlData: UrlData,
            versionName: String
        ): VersionData = versions.first { it.version == versionName }

        override suspend fun getAllVersions(urlData: UrlData): List<VersionData> = versions

        override suspend fun downloadByVersion(
            urlData: UrlData,
            version: VersionData,
            fileNamePattern: String?
        ): File? = throw IllegalStateException("ダウンロードしてはならない")

        @Deprecated("unused")
        override suspend fun downloadLatest(
            url: String,
            fileNamePattern: String?
        ): File? = null
    }

    private class SingleRepositoryManager : RepositoryManager {
        override suspend fun getAvailablePlugins(): List<String> = listOf(PLUGIN)

        override suspend fun getRepositoryFile(pluginName: String): RepositoryFile? =
            RepositoryFile(id = PLUGIN, repositories = listOf(RepositoryConfig("github", "example/switch-test")))
                .takeIf { pluginName == PLUGIN }

        override suspend fun getAvailableSources(): List<PluginRepositorySource> = emptyList()

        override fun getRepositorySources(): List<PluginRepositorySource> = emptyList()
    }

    private val lifecycleService: PluginLifecycleService by inject()
    private val updateService: PluginUpdateService by inject()
    private val infoService: PluginInfoService by inject()
    private val metadataManager: PluginMetadataManager by inject()
    private val pluginDirectory: PluginDirectory by inject()

    private lateinit var mpmFile: File

    @BeforeEach
    fun setUp() {
        loadKoinModules(
            module {
                single<RepositoryManager> { SingleRepositoryManager() }
                single<DownloaderRepository> { NoDownload() }
            }
        )
        mpmFile = File(pluginDirectory.getRootDirectory().apply { mkdirs() }, "mpm.json")
        mpmFile.writeText("""{"schemaVersion": 2, "name": "test", "plugins": {}}""")
    }

    @AfterEach
    fun tearDown() {
        mpmFile.delete()
        // 状態を変える操作が作り直すロックファイル
        File(pluginDirectory.getRootDirectory(), "mpm-lock.yaml").delete()
        metadataManager.deleteMetadata(PLUGIN)
    }

    private suspend fun requirement() = infoService.checkOutdated(PluginName(PLUGIN)).getOrNull()?.versionRequirement

    @Test
    @DisplayName("latest and a pin can be exchanged without a download")
    fun exchangesLatestAndPin() =
        runBlocking {
            val name = PluginName(PLUGIN)
            assertTrue(lifecycleService.add(name, VersionSpecifier.Latest).isRight())
            assertEquals("latest", requirement())

            assertTrue(updateService.switchVersion(name, "v2.0.0").isRight())
            assertEquals("v2.0.0", requirement())

            assertTrue(updateService.switchVersion(name, "latest").isRight())
            assertEquals("latest", requirement())
        }

    @Test
    @DisplayName("the requirement stays when moving to the latest version fails")
    fun keepsRequirementWhenDownloadFails() =
        runBlocking {
            val name = PluginName(PLUGIN)
            assertTrue(lifecycleService.add(name, VersionSpecifier.Fixed("v1.0.0")).isRight())

            assertTrue(updateService.switchVersion(name, "latest").isLeft())
            assertEquals("v1.0.0", requirement())
        }

    private companion object {
        const val PLUGIN = "SwitchRequirementTest"
    }
}