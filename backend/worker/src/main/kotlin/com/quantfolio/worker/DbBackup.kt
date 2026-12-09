package com.quantfolio.worker

import com.quantfolio.alert.AlertPublisher
import com.quantfolio.alert.pyIsoformat
import com.quantfolio.common.MarketClock
import com.quantfolio.common.RedisKeys
import com.quantfolio.domain.alert.AlertSeverity
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Duration
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** pg_dump 접속 정보(비밀번호는 환경변수로만 넘긴다 — 프로세스 목록·로그 노출 방지). */
data class DbConn(val host: String, val port: String, val user: String, val password: String, val dbname: String) {
    override fun toString() = "DbConn($user@$host:$port/$dbname)"
}

/** 덤프를 out 에 쓴다. 테스트에서 교체 가능. */
fun interface Dumper {
    fun dump(conn: DbConn, out: OutputStream)
}

/** 기본 pg_dump 실행 — `pg_dump | gzip` 을 셸 없이(stdout 을 받아 호출자가 gzip). */
object PgDump : Dumper {
    override fun dump(conn: DbConn, out: OutputStream) {
        val pb = ProcessBuilder("pg_dump", "-h", conn.host, "-p", conn.port, "-U", conn.user, "-d", conn.dbname)
        pb.environment()["PGPASSWORD"] = conn.password
        val proc = pb.start()
        // stderr 를 따로 비워야 파이프가 차서 pg_dump 가 멈추지 않는다
        val stderr = java.util.concurrent.CompletableFuture.supplyAsync { proc.errorStream.readAllBytes() }
        proc.inputStream.use { it.transferTo(out) }
        val code = proc.waitFor()
        if (code != 0) throw IllegalStateException("pg_dump 종료코드 $code: ${String(stderr.get()).trim()}")
    }
}

/**
 * 야간 DB 백업(원본 `worker.backup_database`·`check_backup_freshness`). pg_dump+gzip → `/backups/quant_YYYYMMDD_HHMMSS.sql.gz`
 * (tmp 에 쓰고 끝까지 풀어 완료 표식을 확인한 뒤 이름 변경), 14일 보존, 성공 시각을 Redis 에 기록. 실패는 critical 알림(결과로 표현하고 예외는 던지지 않는다).
 * [copyDir] 가 있으면 검증된 백업을 그곳에도 복사한다(Docker 볼륨과 다른 호스트 경로 — 볼륨 삭제·손상 대비). 복사 실패는 따로 critical.
 */
@Component
class DbBackup(
    private val alerts: AlertPublisher,
    private val redis: StringRedisTemplate,
    private val clock: Clock,
    @Value("\${spring.datasource.url}") private val jdbcUrl: String,
    @Value("\${spring.datasource.username:quant}") private val dbUser: String,
    @Value("\${spring.datasource.password:}") private val dbPassword: String,
    @Value("\${quantfolio.backup-dir:/backups}") private val backupDir: String,
    @Value("\${quantfolio.backup-copy-dir:}") private val copyDir: String,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    var dumper: Dumper = PgDump

    /** `jdbc:postgresql://host:port/db?...` → 접속 정보. */
    fun conn(): DbConn {
        val u = URI(jdbcUrl.removePrefix("jdbc:"))
        return DbConn(u.host ?: "db", (if (u.port > 0) u.port else 5432).toString(), dbUser.ifEmpty { "quant" }, dbPassword, u.path.removePrefix("/").ifEmpty { "quant" })
    }

    fun backup(): Map<String, Any?> {
        val dir = Path.of(backupDir)
        Files.createDirectories(dir)
        val ts = clock.instant().atZone(MarketClock.KST).format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        val out = dir.resolve("quant_$ts.sql.gz")
        val tmp = dir.resolve("quant_$ts.sql.gz.tmp")
        val size = try {
            GZIPOutputStream(Files.newOutputStream(tmp)).use { dumper.dump(conn(), it) }
            verify(tmp)
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING)
            Files.size(out)
        } catch (e: Exception) {
            Files.deleteIfExists(tmp)
            log.error("DB 백업 실패: {}", e.message)
            alerts.publish(null, 0, AlertSeverity.critical, "야간 DB 백업 실패: ${e.message}", "db_backup_failed")
            return linkedMapOf("ok" to false, "error" to e.message)
        }
        val removed = prune(dir)
        redis.opsForValue().set(RedisKeys.BACKUP_LAST_SUCCESS, pyIsoformat(clock.instant().atZone(MarketClock.KST)))
        val copy = copyDir.ifBlank { null }?.let { copyOut(out, Path.of(it)) }
        val result = linkedMapOf<String, Any?>("ok" to true, "path" to out.toString(), "size_bytes" to size, "removed" to removed, "copy" to copy)
        log.info("DB 백업 완료: {}", result)
        return result
    }

    /**
     * 끝까지 풀어 gzip CRC 를 확인하고, 마지막 청크 두 개(64KB 이상)에 pg_dump 완료 표식이 있는지 본다(중간에 끊긴 덤프는 표식이 없다).
     * 표식 뒤에 unrestrict 메타명령 줄이 붙는 pg_dump 버전이 있어 마지막 줄이 아니라 꼬리 구간에서 찾는다.
     */
    private fun verify(file: Path) {
        var prev = ByteArray(0)
        var cur = ByteArray(0)
        GZIPInputStream(Files.newInputStream(file)).use { input ->
            val buf = ByteArray(CHUNK_BYTES)
            while (true) {
                val n = input.readNBytes(buf, 0, buf.size) // 마지막 청크 외엔 꽉 채워 읽는다
                if (n == 0) break
                prev = cur
                cur = buf.copyOf(n)
                if (n < buf.size) break
            }
        }
        check(DUMP_COMPLETE in String(prev + cur, Charsets.UTF_8)) { "백업 검증 실패 — 덤프 완료 표식 없음(잘린 덤프)" }
    }

    /** 다른 경로로 복사(tmp → 이름 변경)하고 그곳도 같은 보존기간으로 정리한다. 실패하면 critical 알림 후 null. */
    private fun copyOut(src: Path, dir: Path): String? = try {
        Files.createDirectories(dir)
        val dest = dir.resolve(src.fileName)
        val tmp = dir.resolve("${src.fileName}.tmp")
        Files.copy(src, tmp, StandardCopyOption.REPLACE_EXISTING)
        Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING)
        prune(dir)
        dest.toString()
    } catch (e: Exception) {
        log.error("DB 백업 사본 복사 실패: {}", e.message)
        alerts.publish(null, 0, AlertSeverity.critical, "DB 백업 사본 복사 실패($dir): ${e.message}", "db_backup_copy_failed")
        null
    }

    /** 보존기간(14일)을 넘긴 `quant_*.sql.gz` 삭제(mtime 기준). */
    private fun prune(dir: Path): List<String> {
        val cutoff = clock.instant().minus(Duration.ofDays(RETENTION_DAYS))
        return Files.list(dir).use { s ->
            s.filter { val n = it.fileName.toString(); n.startsWith("quant_") && n.endsWith(".sql.gz") }
                .filter { Files.getLastModifiedTime(it).toInstant().isBefore(cutoff) }
                .toList()
        }.map { Files.deleteIfExists(it); it.fileName.toString() }
    }

    private companion object {
        const val RETENTION_DAYS = 14L
        const val CHUNK_BYTES = 64 * 1024
        const val DUMP_COMPLETE = "-- PostgreSQL database dump complete"
    }
}
