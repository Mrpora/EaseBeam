package io.easebeam.app.history

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import io.easebeam.domain.lan.PlayRecord
import io.easebeam.domain.lan.PlayRecordPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * play_record 单表行（M2-W5 T2，设计 §3.6 完整版 C 持久化面）：列名 snake_case 与
 * [PlayRecord] 十字段一一对应，映射收口在文件底部 [PlayRecord.toEntity]/[PlayRecordEntity.toDomain]。
 *
 * **identity_key 冗余列**：[PlayRecordPolicy.identityKey] 的落盘副本——查询按
 * （identity_type, identity_key）双条件 WHERE 命中，不在读时重算键（防上游 Policy
 * 演进后新旧行键口径漂移：键随写入时刻的 Policy 固化）。冗余列经映射处写入
 * （[PlayRecord.toEntity] 内调用 [PlayRecordPolicy.identityKey]，本文件外无人
 * 生成此列值）。
 *
 * **索引披露**：建复合索引 (identity_type, identity_key) 而非仅 identity_key 单列
 * ——查询恒为双条件（分型防跨类型同键碰撞，见 [PlayRecordDao.findByIdentity]），
 * 复合索引即查询形态；**非唯一索引**——LAN serverId=""/PUSH 空标题的退化形态理论
 * 跨类型同键（T1 ②席 nano 移交）——**该论证仅对 identity_key 单列唯一索引成立**
 * （复合唯一 (identity_type, identity_key) 因 type 不同仍放行该形态）；分型归并由
 * [HistoryStore.upsert] 的双条件查询保证（upsert 已保证 (type,key) 组合唯一，非唯一
 * 复合索引选择安全且经 androidTest 例②四重验证）。
 *
 * identity_type 存枚举 name 字符串（TEXT）而非 ordinal——ordinal 受枚举声明序
 * 漂移影响，name 稳定且人读可辨；domain↔entity 映射处 valueOf 双向收口。
 */
@Entity(
    tableName = "play_record",
    indices = [Index(value = ["identity_type", "identity_key"])],
)
data class PlayRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "identity_type") val identityType: String,
    @ColumnInfo(name = "server_id") val serverId: String,
    @ColumnInfo(name = "path_or_uri") val pathOrUri: String,
    @ColumnInfo(name = "last_res_url") val lastResUrl: String,
    @ColumnInfo(name = "display_title") val displayTitle: String,
    @ColumnInfo(name = "position_ms") val positionMs: Long,
    @ColumnInfo(name = "duration_ms") val durationMs: Long,
    @ColumnInfo(name = "last_played_at") val lastPlayedAt: Long,
    @ColumnInfo(name = "video_mime") val videoMime: String,
    @ColumnInfo(name = "identity_key") val identityKey: String,
)

/**
 * play_record 单表 DAO（M2-W5 T2）——全部 suspend（Room 自动派发到自身 IO 执行器，
 * 调用侧再经 [HistoryStore] 的 withContext(Dispatchers.IO) 双保险），禁
 * allowMainThreadQueries 主线程直查路径。
 *
 * **分型查询纪律**（T1 ②席 nano 移交）：[findByIdentity] 的 WHERE 恒带
 * identity_type + identity_key 双条件——LAN serverId=""（脏数据/退化形态）与 PUSH
 * 空标题的键理论相同（键="\n<path>"），单 identity_key 条件会跨类型误归并。
 */
@Dao
interface PlayRecordDao {

    /** REPLACE 冲突策略：主键命中即整行覆盖（[HistoryStore.upsert] 的 id 继承前提） */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: PlayRecordEntity): Long

    /** 按身份键查（identity_type+identity_key 双条件，分型防跨类型同键） */
    @Query(
        "SELECT * FROM play_record WHERE identity_type = :identityType AND identity_key = :identityKey LIMIT 1",
    )
    suspend fun findByIdentity(identityType: String, identityKey: String): PlayRecordEntity?

    /**
     * 最近播放倒序分页（历史页读取口径；limit 语义=SQL LIMIT，裁剪读侧执行）。
     * W5 T5 顺带补次级排序 `id DESC`（T2 ②席 I-2 移交裁决采纳）：同 last_played_at
     * 的记录此前顺序不稳（SQLite 无保证次序），补自增主键倒序=同刻新写者在前，一行
     * 成本换稳定序；现有 androidTest 断言均用相异时间戳，不受影响。
     */
    @Query("SELECT * FROM play_record ORDER BY last_played_at DESC, id DESC LIMIT :limit")
    suspend fun allByRecent(limit: Int): List<PlayRecordEntity>

    /** 按 serverId 计 LAN 记录数（M9 T1：主页 tab 续播角标聚合；SQL 过滤 identity_type） */
    @Query("SELECT COUNT(*) FROM play_record WHERE identity_type = 'LAN' AND server_id = :serverId")
    suspend fun countLanByServer(serverId: String): Int

    /** 按主键删除单条 */
    @Query("DELETE FROM play_record WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** 清空全表（设置面"清空历史"口径，T5 消费） */
    @Query("DELETE FROM play_record")
    suspend fun deleteAll()
}

/**
 * Room 数据库持有者（M2-W5 T2）。任务书钉面为"同文件三件"（Entity/DAO/Store），
 * @Database 持有者是 Room 硬性要求的第四件——同文件内随行披露，不外溢独立文件。
 *
 * **版本=1，exportSchema=false**（W5 首版）：迁移策略走
 * [HistoryStore] 构造处的 fallbackToDestructiveMigration（破坏性重建披露见彼处），
 * 不携带 schema JSON 导出基线；后续若引入真迁移，再补 exportSchema 与版本管理。
 */
@Database(entities = [PlayRecordEntity::class], version = 1, exportSchema = false)
abstract class HistoryDatabase : RoomDatabase() {
    abstract fun playRecordDao(): PlayRecordDao
}

/**
 * 播放历史持久层薄封装（M2-W5 T2，设计 §3.6 完整版 C）：Room 单表 play_record +
 * 身份键 upsert/分型查询/倒序分页/删除清空 + [recordPosition] 位置回退收口。
 *
 * **Room 选型披露**：
 * - 数据库文件 `play_history.db`（进程单实例语义由调用方持有单例保证，本类无锁）；
 * - **fallbackToDestructiveMigration 明确启用**——W5 首版 schema=1，当前无旧版本
 *   库；未来 schema 升级若未配套 Migration，旧库将被**整库删除重建**（历史记录
 *   全丢）。取舍：播放历史属**记忆性数据**（可再生成、丢失仅损体验不损正确性），
 *   首版不为它引入迁移维护成本；续播断点丢失的可接受性由设计 §3.6 背书。
 * - 线程模型：DAO 全 suspend + 本类公开方法一律 withContext(Dispatchers.IO)
 *   （Room suspend DAO 自身已在 IO 执行器派发，此处再包一层为纪律显式化——
 *   禁 allowMainThreadQueries 主线程直查）；调用方以协程 scope 消费。
 * - T1 Policy 收口：identity_key 生成（[PlayRecord.toEntity]）、位置回退判定
 *   （[recordPosition] 走 [PlayRecordPolicy.nextPosition]）都在本文件内完成，
 *   调用方**禁止绕过 Policy 自行判位置回退**。
 *
 * **LRU 裁剪口径披露**：[PlayRecordPolicy.HISTORY_LIMIT]=200 在 T2 消费为
 * [allByRecent] 的读侧默认 limit；写侧（[upsert]）不主动裁剪超限旧行——读侧
 * 分页已保证历史页只呈现最近 200 条，写侧物理裁剪留给后续 task 按需补
 * （避免 upsert 语义超出任务书钉面）。
 *
 * 测试通道：[inMemory] internal 工厂供 androidTest 用 in-memory 库构造（同模块
 * internal 可见），生产路径恒走磁盘库构造（破坏性迁移见上）。
 */
class HistoryStore internal constructor(internal val db: HistoryDatabase) {

    /** 生产构造：磁盘库 play_history.db（破坏性迁移披露见类 KDoc） */
    constructor(context: Context) : this(
        Room.databaseBuilder(context.applicationContext, HistoryDatabase::class.java, DB_NAME)
            .fallbackToDestructiveMigration()
            .build(),
    )

    private val dao: PlayRecordDao = db.playRecordDao()
    private val legacyMigrationMutex = Mutex()
    @Volatile
    private var legacyMigrated = false

    /**
     * 身份键 upsert：按 [r] 的 identityType+identityKey 查已有行——查有则继承其
     * id 后整行 REPLACE（保身份键唯一，不新增行）；查无则 insert（id=0 走
     * autogen）。其余十字段以 [r] 为写入事实源（调用方传当前播放态元数据）。
     */
    suspend fun upsert(r: PlayRecord) {
        withContext(Dispatchers.IO) {
            if (!legacyMigrated) {
                legacyMigrationMutex.withLock {
                    if (!legacyMigrated) {
                        db.withTransaction { migrateLegacyPushKeys() }
                        legacyMigrated = true
                    }
                }
            }
            db.withTransaction {
                val existing = dao.findByIdentity(r.identityType.name, PlayRecordPolicy.identityKey(r))
                val toWrite = if (existing != null) r.copy(id = existing.id) else r
                dao.insert(toWrite.toEntity())
            }
        }
    }

    /**
     * 旧键存量一次性收敛（D-M10-2 真机修复配套）：键口径变更（PUSH=`title+去查询
     * path`，D-M10-2 前为 `title+url 全文`）后，旧设备已落库的 PUSH 行 identity_key
     * 仍是旧口径——每次 upsert 前全表扫描 PUSH 行，identity_key 与新口径不符者按新键
     * 归并（同新键多行→保留 last_played_at 最新、位置取其最大（续播语义=看得最远的
     * 一次），其余整行删除）。幂等：首轮收敛后所有行即新键，扫描退化零写；PUSH 行
     * ≤200（LRU 上限），成本可忽略。不走 Room schema 迁移（数据级变更非 schema 级，
     * 避开破坏性重建——类 KDoc 披露面）。
     */
    private suspend fun migrateLegacyPushKeys() {
        val pushRows = dao.allByRecent(PlayRecordPolicy.HISTORY_LIMIT)
            .filter { it.identityType == PlayRecord.IdentityType.PUSH.name }
        // 全新键即零写早退（幂等收敛：首轮后恒走此口）
        if (pushRows.all { it.identityKey == PlayRecordPolicy.identityKey(it.toDomain()) }) return
        val groups = linkedMapOf<String, MutableList<PlayRecordEntity>>()
        for (entity in pushRows) {
            val domainRow = entity.toDomain()
            groups.getOrPut(PlayRecordPolicy.identityKey(domainRow)) { mutableListOf() }.add(entity)
        }
        for ((_, group) in groups) {
            val newest = group.maxBy { it.lastPlayedAt }
            val newKey = PlayRecordPolicy.identityKey(newest.toDomain())
            if (group.size == 1 && group[0].identityKey == newKey) continue
            // 归并：保留 last_played_at 最新一行（继承其 id=后续 upsert 命中 REPLACE），
            // 位置取组内最大（续播语义=看得最远的一次）；其余行删除
            val bestPosition = group.maxOf { it.positionMs }
            for (row in group) if (row.id != newest.id) dao.deleteById(row.id)
            dao.insert(newest.copy(identityKey = newKey, positionMs = bestPosition))
        }
    }

    /**
     * 按记录的 identityType+identityKey 查（分型双条件，防 LAN 退化 serverId=""/
     * PUSH 空标题理论跨类型同键误归并）；无命中返回 null。
     */
    suspend fun findByIdentity(r: PlayRecord): PlayRecord? = withContext(Dispatchers.IO) {
        dao.findByIdentity(r.identityType.name, PlayRecordPolicy.identityKey(r))?.toDomain()
    }

    /**
     * 最近播放倒序列表（last_played_at DESC，SQL LIMIT 读侧分页）；[limit] 默认
     * [PlayRecordPolicy.HISTORY_LIMIT]（200 条 LRU 上限的读侧消费口径，见类 KDoc）。
     */
    suspend fun allByRecent(limit: Int = PlayRecordPolicy.HISTORY_LIMIT): List<PlayRecord> =
        withContext(Dispatchers.IO) {
            dao.allByRecent(limit).map { it.toDomain() }
        }

    /**
     * 按 serverId 统计 LAN 续播记录数（M9 T1 主页 tab 富卡 chips 数据面）：聚合
     * [PlayRecordDao.countLanByServer]，identity_type='LAN' SQL 过滤（PUSH 记录
     * 不计入；无命中=0）。
     */
    suspend fun continueCountFor(serverId: String): Int = withContext(Dispatchers.IO) {
        dao.countLanByServer(serverId)
    }

    /** 按主键删除单条（历史页单条滑删口径，T5 消费） */
    suspend fun deleteById(id: Long) {
        withContext(Dispatchers.IO) { dao.deleteById(id) }
    }

    /** 清空全表（设置面"清空历史"口径，T5 消费） */
    suspend fun clearAll() {
        PlayRecorder.notifyHistoryCleared()
        withContext(Dispatchers.IO) { dao.deleteAll() }
    }

    /**
     * 高频位置续写钩子（T3 播放面消费；T1 Policy 单点收口）：按 [r] 身份查旧行→
     * [PlayRecordPolicy.nextPosition] 收口新位置→[upsert]。
     *
     * - 查有旧行：positionMs = nextPosition(old, [newPlayedMs])——前进写新位置、
     *   回退（从头重看）保留旧位置，判定只经 Policy，本类不自行复算；
     * - 查无旧行：无旧位置可回退，positionMs = [newPlayedMs]（等价于对空位收口）。
     * - 展示字段（标题/时长/resUrl/mime 等）以 [r] 为事实源整行刷新（当前播放态
     *   元数据口径）；落库门 [PlayRecordPolicy.shouldRecord]（>=5 分钟）由调用方
     *   （T3）在进入本钩子前判定，本方法不二次设门（任务书钉面：查→收口→upsert
     *   三步，无门步骤）。
     */
    suspend fun recordPosition(r: PlayRecord, newPlayedMs: Long) {
        withContext(Dispatchers.IO) {
            ensureLegacyMigrated()
            db.withTransaction {
                val old = dao.findByIdentity(r.identityType.name, PlayRecordPolicy.identityKey(r))?.toDomain()
                val positionMs = if (old != null) PlayRecordPolicy.nextPosition(old, newPlayedMs) else newPlayedMs
                // 在同一事务内查+算+写，且仅使用事务内实时查到的 old.id（无旧行时传 0 走自增），避免复活并发删除行
                val toWrite = r.copy(id = old?.id ?: 0L, positionMs = positionMs)
                dao.insert(toWrite.toEntity())
            }
        }
    }

    private suspend fun ensureLegacyMigrated() {
        if (!legacyMigrated) {
            legacyMigrationMutex.withLock {
                if (!legacyMigrated) {
                    db.withTransaction { migrateLegacyPushKeys() }
                    legacyMigrated = true
                }
            }
        }
    }

    internal companion object {
        private const val DB_NAME = "play_history.db"

        /** androidTest 专用通道：in-memory 库构造（internal 同模块可见；生产禁走） */
        internal fun inMemory(context: Context): HistoryStore = HistoryStore(
            Room.inMemoryDatabaseBuilder(context.applicationContext, HistoryDatabase::class.java).build(),
        )
    }
}

/** domain [PlayRecord] → entity（identity_key 冗余列在此处经 Policy 生成，别处禁造） */
private fun PlayRecord.toEntity(): PlayRecordEntity = PlayRecordEntity(
    id = id,
    identityType = identityType.name,
    serverId = serverId,
    pathOrUri = pathOrUri,
    lastResUrl = lastResUrl,
    displayTitle = displayTitle,
    positionMs = positionMs,
    durationMs = durationMs,
    lastPlayedAt = lastPlayedAt,
    videoMime = videoMime,
    identityKey = PlayRecordPolicy.identityKey(this),
)

/** entity → domain [PlayRecord]（identityType name 反查；库只被本文件写入，name 恒合法） */
private fun PlayRecordEntity.toDomain(): PlayRecord = PlayRecord(
    id = id,
    identityType = PlayRecord.IdentityType.valueOf(identityType),
    serverId = serverId,
    pathOrUri = pathOrUri,
    lastResUrl = lastResUrl,
    displayTitle = displayTitle,
    positionMs = positionMs,
    durationMs = durationMs,
    lastPlayedAt = lastPlayedAt,
    videoMime = videoMime,
)
