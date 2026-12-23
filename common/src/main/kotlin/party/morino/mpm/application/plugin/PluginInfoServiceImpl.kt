/*
 * Written in 2023-2026 by Nikomaru <nikomaru@nikomaru.dev>
 *
 * To the extent possible under law, the author(s) have dedicated all copyright and related and neighboring rights to this software to the public domain worldwide.This software is distributed without any warranty.
 *
 * You should have received a copy of the CC0 Public Domain Dedication along with this software.
 * If not, see <http://creativecommons.org/publicdomain/zero/1.0/>.
 */

package party.morino.mpm.application.plugin

import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.slf4j.Logger
import party.morino.mpm.api.application.model.PluginFilter
import party.morino.mpm.api.application.model.outdated.OutdatedCheckResult
import party.morino.mpm.api.application.model.outdated.OutdatedInfo
import party.morino.mpm.api.application.model.outdated.PluginCheckError
import party.morino.mpm.api.application.model.verify.VerifyEntry
import party.morino.mpm.api.application.model.verify.VerifyStatus
import party.morino.mpm.api.application.plugin.IntegrityVerifier
import party.morino.mpm.api.application.plugin.PluginInfoService
import party.morino.mpm.api.application.plugin.model.detail.PluginDetail
import party.morino.mpm.api.domain.config.PluginDirectory
import party.morino.mpm.api.domain.downloader.DownloaderRepository
import party.morino.mpm.api.domain.downloader.model.UrlData
import party.morino.mpm.api.domain.plugin.dto.version.HistoryEntryDto
import party.morino.mpm.api.domain.plugin.model.ManagedPlugin
import party.morino.mpm.api.domain.plugin.model.PluginName
import party.morino.mpm.api.domain.plugin.model.PluginSpec
import party.morino.mpm.api.domain.plugin.model.VersionDetail
import party.morino.mpm.api.domain.plugin.model.VersionSpecifier
import party.morino.mpm.api.domain.plugin.model.VersionSpecifierParser
import party.morino.mpm.api.domain.plugin.scan.InstalledJarScanner
import party.morino.mpm.api.domain.plugin.scan.model.InstalledJar
import party.morino.mpm.api.domain.plugin.service.PluginMetadataManager
import party.morino.mpm.api.domain.project.model.MpmProject
import party.morino.mpm.api.domain.project.repository.ProjectRepository
import party.morino.mpm.api.domain.repository.RepositoryManager
import party.morino.mpm.api.shared.error.MpmError
import java.io.File

/**
 * プラグイン情報の取得を行うApplication Service実装
 *
 * UseCaseのロジックを直接実装
 */
class PluginInfoServiceImpl :
    PluginInfoService,
    KoinComponent {
    // Koinによる依存性注入
    private val projectRepository: ProjectRepository by inject()
    private val repositoryManager: RepositoryManager by inject()
    private val downloaderRepository: DownloaderRepository by inject()
    private val pluginMetadataManager: PluginMetadataManager by inject()
    private val pluginDirectory: PluginDirectory by inject()
    private val integrityVerifier: IntegrityVerifier by inject()
    private val logger: Logger by inject()

    // pluginsディレクトリの実態を走査するスキャナー（unmanagedのライブスキャンに使用）
    private val installedJarScanner: InstalledJarScanner by inject()

    /**
     * プラグイン一覧を取得する
     *
     * mpm.jsonのプラグインリストとメタデータファイルを組み合わせて
     * ManagedPluginのリストを返す
     */
    override suspend fun list(filter: PluginFilter): List<ManagedPlugin> {
        // ProjectRepositoryを通じてプロジェクトを取得
        val project = projectRepository.find() ?: return emptyList()

        // UNMANAGEDはmpm.jsonのスナップショットではなくpluginsディレクトリの実態を返す
        if (filter == PluginFilter.UNMANAGED) {
            return listUnmanaged(project)
        }

        // 各プラグインのメタデータを読み込んでManagedPluginに変換
        val managedPlugins =
            project.plugins.mapNotNull { (pluginName, spec) ->
                // unmanagedはメタデータを持たないため、UNMANAGED以外のフィルタでは対象外
                if (spec is PluginSpec.Unmanaged) return@mapNotNull null

                // メタデータを読み込む。読み込みに失敗しても黙って捨てず、
                // 「登録済みだがメタデータ不明」として残す（未登録と区別できるようにするため）
                val dto =
                    pluginMetadataManager.loadMetadata(pluginName.value).getOrNull()
                        ?: return@mapNotNull ManagedPlugin.createMetadataUnavailable(pluginName.value)

                // DTOからドメインエンティティに変換
                ManagedPlugin.fromDto(dto)
            }

        // フィルタに応じた絞り込み
        // メタデータ不明のエントリはisOutdated()もisLockedもfalseになるため、
        // OUTDATED/LOCKEDからは条件式によって自然に除外される
        return when (filter) {
            PluginFilter.OUTDATED -> managedPlugins.filter { it.isOutdated() }
            PluginFilter.LOCKED -> managedPlugins.filter { it.isLocked }
            else -> managedPlugins
        }
    }

    /**
     * pluginsディレクトリを走査して管理外プラグインの一覧を返す
     *
     * mpm.jsonのスナップショットではなく、現在ディレクトリに置かれているJARを反映する。
     * init後に追加されたJARも検出できる。
     *
     * 判定は「mpm.jsonのキーとの名前一致」だけでなく「メタデータに記録されたJARファイル名との一致」でも行う。
     * mpm.jsonの管理名（リポジトリのslug等）とJAR内のplugin.ymlの名前は必ずしも一致しないため、
     * 名前だけで突き合わせると管理済みのJARを管理外と誤判定してしまう。
     *
     * @param project 現在のmpm.json
     * @return 管理外プラグインの一覧
     */
    private fun listUnmanaged(project: MpmProject): List<ManagedPlugin> {
        // mpm.jsonのキーは大文字小文字を無視して突き合わせる（removeUnmanagedの既存挙動に合わせる）
        val specsByLowerName =
            project.plugins.entries.associate { (pluginName, spec) ->
                pluginName.value.lowercase() to spec
            }

        return selectUnmanaged(
            installedJars = installedJarScanner.scan(),
            specsByLowerName = specsByLowerName,
            managedJarFileNames = collectManagedJarFileNames(project)
        ).map { installedJar -> ManagedPlugin.createUnmanaged(installedJar.name) }
    }

    /**
     * 管理下プラグインのメタデータに記録された、配置済みJARのファイル名を集める
     *
     * メタデータを読めないプラグイン（METADATA_UNAVAILABLE相当）やfileName未記録のものは
     * 突き合わせに使えないため単に除外する。
     *
     * @param project 現在のmpm.json
     * @return 小文字化したJARファイル名の集合
     */
    private fun collectManagedJarFileNames(project: MpmProject): Set<String> =
        project.plugins
            // unmanagedはメタデータを持たないため対象外
            .filterValues { it !is PluginSpec.Unmanaged }
            .keys
            .mapNotNull { pluginName ->
                pluginMetadataManager
                    .loadMetadata(pluginName.value)
                    .getOrNull()
                    ?.mpmInfo
                    ?.download
                    ?.fileName
                    ?.takeIf { it.isNotBlank() }
                    ?.lowercase()
            }.toSet()

    /**
     * プラグインの利用可能なバージョン一覧を取得する
     *
     * PluginVersionsUseCaseImplから移行したロジック
     */
    override suspend fun getVersions(name: PluginName): Either<MpmError, List<VersionDetail>> {
        // ProjectRepositoryを通じてプロジェクトの存在を確認
        if (!projectRepository.exists()) {
            return MpmError.ProjectError.ConfigNotFound.left()
        }

        // リポジトリファイルを取得
        val repositoryFile =
            repositoryManager.getRepositoryFile(name.value)
                ?: return MpmError.PluginError.RepositoryNotFound(name.value).left()

        // リポジトリ設定から最初のリポジトリを取得
        val firstRepository =
            repositoryFile.repositories.firstOrNull()
                ?: return MpmError.PluginError.RepositoryNotFound(name.value).left()

        // RepositoryConfigからUrlDataを作成
        val urlData =
            createUrlData(firstRepository.type, firstRepository.repositoryId)
                ?: return MpmError.PluginError.UnsupportedRepository(firstRepository.type).left()

        // すべてのバージョンを取得
        val versions =
            try {
                downloaderRepository.getAllVersions(urlData)
            } catch (e: Exception) {
                // 上流リポジトリの一時障害はクライアントの指定ミスと区別する（HTTPでは503を返す）
                return MpmError.PluginError
                    .UpstreamUnavailable(
                        name.value,
                        "バージョン情報の取得に失敗しました: ${e.message}"
                    ).left()
            }

        // versionPatternを取得（リポジトリ設定から）
        val versionPattern = firstRepository.versionPattern

        // バージョン番号のリストをVersionDetailに変換して返す
        return versions
            .map { versionData ->
                VersionDetail.fromRaw(versionData.version, versionPattern)
            }.right()
    }

    /**
     * プラグインのインストール履歴を取得する
     *
     * メタデータに記録された履歴をそのまま（古い順で）返す。
     * ネットワークアクセスは行わず、ローカルのメタデータのみを参照する。
     */
    override suspend fun getHistory(name: PluginName): Either<MpmError, List<HistoryEntryDto>> {
        // メタデータが読めない場合は履歴を辿れないためエラーとする
        val metadata =
            pluginMetadataManager.loadMetadata(name.value).getOrElse {
                return MpmError.PluginError.MetadataNotFound(name.value).left()
            }

        return metadata.mpmInfo.history.right()
    }

    /**
     * 特定のプラグインの更新情報を確認する
     *
     * CheckOutdatedUseCaseImplから移行したロジック
     */
    override suspend fun checkOutdated(name: PluginName): Either<MpmError, OutdatedInfo?> {
        // ProjectRepositoryを通じてプロジェクトを取得（パースエラーも区別する）
        val project = projectRepository.findOrError().getOrElse { return it.left() }

        // プラグインが管理対象に含まれているか確認
        if (project.getPluginSpec(name) == null) {
            return MpmError.PluginError.NotManaged(name.value).left()
        }

        // メタデータを読み込む
        val metadata =
            pluginMetadataManager.loadMetadata(name.value).getOrElse {
                return MpmError.PluginError.MetadataNotFound(name.value).left()
            }

        // リポジトリファイルを取得
        val repositoryFile =
            repositoryManager.getRepositoryFile(name.value)
                ?: return MpmError.PluginError.RepositoryNotFound(name.value).left()

        // リポジトリ設定から最初のリポジトリを取得
        val firstRepository =
            repositoryFile.repositories.firstOrNull()
                ?: return MpmError.PluginError.RepositoryNotFound(name.value).left()

        // RepositoryConfigからUrlDataを作成
        val urlData =
            createUrlData(firstRepository.type, firstRepository.repositoryId)
                ?: return MpmError.PluginError.UnsupportedRepository(firstRepository.type).left()

        // 「更新先（target）」と「上流の最新（latest）」を別々に決める。
        //
        // target: mpm.json の指定が指す、インストールされているべきバージョン
        // - Fixed: mpm.jsonが指定するバージョンそのもの（pin / rollback の固定をリポジトリ最新で巻き戻さない）
        // - Tag: 該当チャンネルの最新
        // - それ以外: 絶対的な最新
        // Tag/latestではチャンネル設定(versionMatcher/useUpstreamLabel)を尊重する
        //
        // latest: mpm.json の指定に関わらず、リポジトリが今提供している最新
        // - Fixed でもここは上流を見る。固定値を latest として記録すると、metadata / list / doctor から
        //   「上流に新しい版がある」というシグナルが消えてしまうため（issue #452）
        // - Tag / Latest では target と同じ値
        val pluginSpec = project.getPluginSpec(name)
        val versionSpecifier = (pluginSpec as? PluginSpec.Managed)?.versionRequirement
        val targetVersionName =
            if (versionSpecifier is VersionSpecifier.Fixed) {
                // 固定指定はリポジトリを参照しない。installAll側のresolveExpectedVersionと同じ方針
                versionSpecifier.version
            } else {
                try {
                    if (versionSpecifier is VersionSpecifier.Tag) {
                        ChannelVersionResolver
                            .resolveTag(
                                downloaderRepository,
                                urlData,
                                firstRepository,
                                versionSpecifier.tag
                            )?.version
                            ?: return MpmError.PluginError
                                .VersionResolutionFailed(
                                    name.value,
                                    "tag '${versionSpecifier.tag}' に該当するバージョンが見つかりません"
                                ).left()
                    } else {
                        ChannelVersionResolver
                            .resolveLatest(
                                downloaderRepository,
                                urlData,
                                firstRepository
                            ).version
                    }
                } catch (e: Exception) {
                    // 上流の一時障害はクライアントの指定ミスと区別する（HTTPでは503を返す）
                    return MpmError.PluginError
                        .UpstreamUnavailable(
                            name.value,
                            "最新バージョンの取得に失敗しました: ${e.message}"
                        ).left()
                }
            }
        val upstreamLatestName =
            if (versionSpecifier is VersionSpecifier.Fixed) {
                // 固定指定では上流の最新は「参考情報」であり、チェックの成否（installed == pinned）には関係しない。
                // そのため上流障害でチェック全体を失敗させず、前回記録した latest を維持して警告だけ残す。
                // 固定値へ倒すと、一時障害のたびに「上流に新版がある」情報が消えて #452 の状態に戻ってしまう
                try {
                    ChannelVersionResolver.resolveLatest(downloaderRepository, urlData, firstRepository).version
                } catch (e: Exception) {
                    logger.warn("[$name] 上流の最新バージョンの取得に失敗しました（前回の記録を維持）: ${e.message}")
                    metadata.mpmInfo.version.latest.raw
                        .ifBlank { targetVersionName }
                }
            } else {
                targetVersionName
            }

        // 現在のバージョンと更新先バージョンを正規化して比較
        val versionPattern = metadata.mpmInfo.versionPattern
        val currentNormalized = VersionDetail.fromRaw(metadata.mpmInfo.version.current.raw, versionPattern).normalized
        val targetNormalized = VersionDetail.fromRaw(targetVersionName, versionPattern).normalized
        val currentVersion = metadata.mpmInfo.version.current.raw
        val needsUpdate = currentNormalized != targetNormalized

        // mpm.json の固定値は正規化表記（例: "0.3.9"）で、上流の raw（例: "v0.3.9"）と文字面が違うことがある。
        // 正規化して同じ版なら「上流に新版がある」とは扱わず、表示上も raw を揃えて誤った注記を防ぐ
        val latestNormalized = VersionDetail.fromRaw(upstreamLatestName, versionPattern).normalized
        val latestVersionName = if (latestNormalized == targetNormalized) targetVersionName else upstreamLatestName

        // チェック結果（上流の最新）をメタデータへ書き戻す。
        // list（yaml読み出し）と outdated（fresh解決）の表示がずれ続けるのを防ぐ。
        // ここではイベントを発火しない。checkOutdated は info / doctor / HTTP API など
        // 多くの経路から呼ばれるため、ここで通知すると同じ内容が何度も飛ぶ。
        // 「mpmが自律的に行ったチェック」だけを通知したいので、発火は UpdateScheduler に集約する。
        // 通知の重複抑制も「latest が前回記録から変わったか」ではなく、スケジューラが持つ
        // 通知済み台帳（OutdatedNotificationLedger）で行う。ここで返る「変化したか」を使うと、
        // 手動の `mpm outdated` が先に latest を書き戻した時点で cron からは変化が見えなくなり、
        // 通知が一度も飛ばなくなるため。
        pluginMetadataManager
            .recordCheckResult(name.value, latestVersionName)
            .onLeft { reason ->
                // 書き戻しの失敗はチェック自体を失敗させない（表示は fresh の値で正しい）
                logger.warn("[$name] チェック結果の記録に失敗しました: $reason")
            }

        return OutdatedInfo(
            pluginName = name.value,
            currentVersion = currentVersion,
            latestVersion = latestVersionName,
            targetVersion = targetVersionName,
            needsUpdate = needsUpdate,
            versionRequirement = versionSpecifier?.let(VersionSpecifierParser::toVersionString)
        ).right()
    }

    /**
     * すべてのプラグインの更新情報を確認する
     *
     * CheckOutdatedUseCaseImplから移行したロジック
     */
    override suspend fun checkAllOutdated(): Either<MpmError, OutdatedCheckResult> {
        // ProjectRepositoryを通じてプロジェクトを取得（パースエラーも区別する）
        val project = projectRepository.findOrError().getOrElse { return it.left() }

        // すべての管理対象プラグインの更新情報を収集
        val outdatedInfoList = mutableListOf<OutdatedInfo>()
        // チェックに失敗したプラグインのエラーを収集
        val checkErrors = mutableListOf<PluginCheckError>()

        for ((pluginName, spec) in project.plugins) {
            // unmanagedの場合はスキップ
            if (spec is PluginSpec.Unmanaged) {
                continue
            }

            // 各プラグインの更新情報を取得し、エラーも記録する
            checkOutdated(pluginName).fold(
                { error ->
                    checkErrors.add(PluginCheckError(pluginName.value, error.message))
                },
                { outdatedInfo ->
                    if (outdatedInfo != null) {
                        outdatedInfoList.add(outdatedInfo)
                    }
                }
            )
        }

        // Sync子の表示バージョンを親の更新先（target）に合わせる（dry-run/outdated表示の一貫性）。
        // 実際の更新では sync: プラグインは自身のリポジトリlatestではなく親のバージョンに追従するため、
        // 表示上も親のtargetを更新先とし、needsUpdate も親のtargetと比較して判定する。
        // 子 -> 同期先（親）のマップを構築し、補正は純粋関数 adjustSyncOutdated に委譲する。
        val syncTargets =
            project.plugins
                .mapNotNull { (pluginName, spec) ->
                    val target =
                        ((spec as? PluginSpec.Managed)?.versionRequirement as? VersionSpecifier.Sync)?.targetPlugin
                    target?.let { pluginName.value to it }
                }.toMap()
        // 子の current（自身のリポジトリの raw）と根の target（固定なら正規化表記）を
        // 同じ物差しで比べるため、sync: 子のバージョン抽出パターンをメタデータから引く
        val versionPatterns =
            syncTargets.keys.associateWith { childName ->
                pluginMetadataManager
                    .loadMetadata(childName)
                    .getOrNull()
                    ?.mpmInfo
                    ?.versionPattern
            }
        val adjustedList = adjustSyncOutdated(outdatedInfoList, syncTargets, versionPatterns)

        return OutdatedCheckResult(adjustedList, checkErrors).right()
    }

    /**
     * インストール済み管理下プラグインの整合性を再検証する
     *
     * 各プラグインのJARからsha256を計算し、メタデータに保存されたsha256と照合する。
     * ネットワークアクセスは行わず、ローカルの検証のみを行う。
     */
    override suspend fun verifyInstalled(): Either<MpmError, List<VerifyEntry>> {
        // ProjectRepositoryを通じてプロジェクトを取得（パースエラーも区別する）
        val project = projectRepository.findOrError().getOrElse { return it.left() }

        val pluginsDir = pluginDirectory.getPluginsDirectory()
        val entries = mutableListOf<VerifyEntry>()

        // unmanagedはメタデータを持たないため対象外とする
        val managedPlugins = project.plugins.filterValues { it !is PluginSpec.Unmanaged }.keys

        for (pluginName in managedPlugins) {
            // 各プラグインの検証結果を1件生成する
            entries.add(verifySinglePlugin(pluginName.value, pluginsDir))
        }

        return entries.right()
    }

    /**
     * 1プラグインの整合性を検証して結果を返す
     *
     * @param pluginName プラグイン名
     * @param pluginsDir プラグインディレクトリ
     */
    private fun verifySinglePlugin(
        pluginName: String,
        pluginsDir: File
    ): VerifyEntry {
        // メタデータが読めない場合はハッシュ未保存として扱う
        val metadata =
            pluginMetadataManager.loadMetadata(pluginName).getOrNull()
                ?: return VerifyEntry(pluginName, VerifyStatus.NO_HASH)

        val download = metadata.mpmInfo.download
        val expectedSha256 = download.sha256

        // 保存済みハッシュがなければ検証不能
        if (expectedSha256.isNullOrBlank()) {
            return VerifyEntry(pluginName, VerifyStatus.NO_HASH)
        }

        // JARファイルを特定（メタデータのfileNameを使用）
        val jarFile = download.fileName?.let { File(pluginsDir, it) }
        if (jarFile == null || !jarFile.exists()) {
            return VerifyEntry(pluginName, VerifyStatus.FILE_MISSING, expectedSha256 = expectedSha256)
        }

        // 実ファイルのsha256を計算して照合
        val actualSha256 = integrityVerifier.computeSha256(jarFile)
        val status =
            if (actualSha256.equals(expectedSha256, ignoreCase = true)) {
                VerifyStatus.OK
            } else {
                VerifyStatus.MISMATCH
            }
        return VerifyEntry(
            pluginName = pluginName,
            status = status,
            expectedSha256 = expectedSha256,
            actualSha256 = actualSha256
        )
    }

    /**
     * 指定プラグインの詳細情報を取得する（`mpm info`）
     */
    override suspend fun getPluginDetail(name: PluginName): Either<MpmError, PluginDetail> {
        // リポジトリファイルを取得
        val repositoryFile =
            repositoryManager.getRepositoryFile(name.value)
                ?: return MpmError.PluginError.RepositoryNotFound(name.value).left()

        // リポジトリ設定から最初のリポジトリを取得
        val firstRepository =
            repositoryFile.repositories.firstOrNull()
                ?: return MpmError.PluginError.RepositoryNotFound(name.value).left()

        // RepositoryConfigからUrlDataを作成
        val urlData =
            createUrlData(firstRepository.type, firstRepository.repositoryId)
                ?: return MpmError.PluginError.UnsupportedRepository(firstRepository.type).left()

        // プロジェクト詳細を取得
        val projectDetail =
            try {
                downloaderRepository.getProjectDetail(urlData)
            } catch (e: Exception) {
                return MpmError.Unknown("プロジェクト詳細の取得に失敗しました: ${e.message}").left()
            } ?: return MpmError.PluginError.NotFound(name.value).left()

        // 最新バージョンを補完（取得できない場合はnullのまま）
        val latestVersion =
            try {
                ChannelVersionResolver.resolveLatest(downloaderRepository, urlData, firstRepository).version
            } catch (e: Exception) {
                null
            }
        val detailWithLatest = projectDetail.copy(latestVersion = latestVersion)

        // ローカルのインストール状態（管理下の場合）を付加する
        val metadata = pluginMetadataManager.loadMetadata(name.value).getOrNull()
        val installedVersion =
            metadata
                ?.mpmInfo
                ?.version
                ?.current
                ?.raw
        val locked = metadata?.mpmInfo?.settings?.lock == true

        return PluginDetail(
            project = detailWithLatest,
            installedVersion = installedVersion,
            locked = locked
        ).right()
    }

    /**
     * リポジトリタイプとIDからUrlDataを作成するヘルパーメソッド
     */
    private fun createUrlData(
        type: String,
        repositoryId: String
    ): UrlData? {
        return when (type.lowercase()) {
            "github" -> {
                // GitHub形式: "owner/repository"
                val parts = repositoryId.split("/")
                if (parts.size != 2) return null
                UrlData.GithubUrlData(owner = parts[0], repository = parts[1])
            }
            "modrinth" -> UrlData.ModrinthUrlData(id = repositoryId)
            "spigotmc" -> UrlData.SpigotMcUrlData(resourceId = repositoryId)
            "hangar" -> {
                // Hangar形式: "owner/project"（ownerを省略したslug単体も許容する）
                val parts = repositoryId.split("/")
                when (parts.size) {
                    2 -> UrlData.HangarUrlData(owner = parts[0], projectName = parts[1])
                    1 -> UrlData.HangarUrlData(owner = "", projectName = parts[0])
                    else -> null
                }
            }
            else -> null
        }
    }

    internal companion object {
        /**
         * 走査結果から管理外のJARだけを選び出す（副作用のない純粋なロジック）
         *
         * 次のいずれかに一致するJARは管理済みとみなして除外する。
         * - mpm.jsonのキーとプラグイン名が一致する（大文字小文字は無視、unmanaged登録は除く）
         * - 管理下プラグインのメタデータに記録されたJARファイル名と実ファイル名が一致する
         *
         * ファイル名照合は、mpm.jsonの管理名とplugin.ymlの名前が食い違う場合の誤検出を防ぐためのもの。
         *
         * @param installedJars 走査で見つかったJARの一覧
         * @param specsByLowerName 小文字化したmpm.jsonのキー -> プラグイン指定
         * @param managedJarFileNames 管理下プラグインのメタデータに記録された小文字のJARファイル名
         * @return 管理外と判定されたJARの一覧（同名のJARは1件に集約される）
         */
        internal fun selectUnmanaged(
            installedJars: List<InstalledJar>,
            specsByLowerName: Map<String, PluginSpec>,
            managedJarFileNames: Set<String>
        ): List<InstalledJar> {
            // ファイル名で管理済みと判明したJARのプラグイン名を集める。
            // 集約(distinctBy)より前に全件から集めることで、旧バージョンのJARが残っていて
            // そちらが代表に選ばれた場合でも管理済みと判定できる。
            val managedJarNames =
                installedJars
                    .filter { it.file.name.lowercase() in managedJarFileNames }
                    .map { it.name.lowercase() }
                    .toSet()

            return installedJars
                // 旧バージョンのJARが残っているなど同名JARが複数ある場合は1件に集約する
                .distinctBy { it.name.lowercase() }
                .filter { installedJar ->
                    val lowerName = installedJar.name.lowercase()
                    // メタデータのファイル名と一致したものは管理済み
                    if (lowerName in managedJarNames) return@filter false
                    // mpm.jsonに未登録、またはunmanagedとして登録されているものが管理外
                    val spec = specsByLowerName[lowerName]
                    spec == null || spec is PluginSpec.Unmanaged
                }
        }
    }
}