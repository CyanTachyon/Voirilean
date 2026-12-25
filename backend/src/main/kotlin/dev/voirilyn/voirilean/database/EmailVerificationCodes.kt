package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.EmailCodePurpose
import dev.voirilyn.voirilean.dataClass.UserId
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greater
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import kotlin.time.Duration.Companion.hours

sealed interface EmailCodeIssueResult {
    data class Issued(val id: Long) : EmailCodeIssueResult
    data class RateLimited(val message: String) : EmailCodeIssueResult
}

sealed interface EmailCodeVerifyResult {
    data class Verified(val userId: UserId?) : EmailCodeVerifyResult
    data object ExpiredOrMissing : EmailCodeVerifyResult
    data object Invalid : EmailCodeVerifyResult
    data object TooManyAttempts : EmailCodeVerifyResult
}

class EmailVerificationCodes : SqlDao<EmailVerificationCodes.EmailVerificationCodeTable>(EmailVerificationCodeTable) {
    object EmailVerificationCodeTable : Table("email_verification_codes") {
        val id = long("id").autoIncrement()
        val email = varchar("email", 255)
        val purpose = enumerationByName<EmailCodePurpose>("purpose", 24)
        val userId = userId("user_id").references(Users.UserTable.id, onDelete = ReferenceOption.CASCADE).nullable()
        val codeHash = varchar("code_hash", 64)
        val attempts = integer("attempts").default(0)
        val consumed = bool("consumed").default(false)
        val expiresAt = timestamp("expires_at")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)

        init {
            index("ix_email_codes_lookup", false, email, purpose, createdAt)
            index("ix_email_codes_expires", false, expiresAt)
        }
    }

    suspend fun issue(
        email: String,
        purpose: EmailCodePurpose,
        userId: UserId?,
        codeHash: String,
        now: Instant,
        expiresAt: Instant,
        cooldownSeconds: Int,
        maxPerHour: Int,
    ): EmailCodeIssueResult = query {
        val latest = select(table.createdAt)
            .where { (table.email eq email) and (table.purpose eq purpose) }
            .orderBy(table.createdAt to SortOrder.DESC).limit(1).singleOrNull()?.get(table.createdAt)
        if (latest != null) {
            val elapsed = (now - latest).inWholeSeconds
            if (elapsed < cooldownSeconds) {
                return@query EmailCodeIssueResult.RateLimited("验证码发送过于频繁，请 ${(cooldownSeconds - elapsed).coerceAtLeast(1)} 秒后再试")
            }
        }
        if (selectAll().where { (table.email eq email) and (table.createdAt greaterEq (now - 1.hours)) }.count() >= maxPerHour) {
            return@query EmailCodeIssueResult.RateLimited("该邮箱 1 小时内发送验证码次数已达上限，请稍后再试")
        }
        update({ (table.email eq email) and (table.purpose eq purpose) and (table.consumed eq false) }) { it[table.consumed] = true }
        val id = insert {
            it[table.email] = email; it[table.purpose] = purpose; it[table.userId] = userId
            it[table.codeHash] = codeHash; it[table.attempts] = 0; it[table.consumed] = false
            it[table.expiresAt] = expiresAt; it[table.createdAt] = now
        }[table.id]
        EmailCodeIssueResult.Issued(id)
    }

    suspend fun verifyAndConsume(
        email: String,
        purpose: EmailCodePurpose,
        expectedUserId: UserId?,
        now: Instant,
        maxAttempts: Int,
        matchesHash: (String) -> Boolean,
    ): EmailCodeVerifyResult = query {
        var cond: Op<Boolean> = (table.email eq email) and (table.purpose eq purpose) and
            (table.consumed eq false) and (table.expiresAt greater now)
        if (expectedUserId != null) cond = cond and (table.userId eq expectedUserId)
        val row = select(table.id, table.userId, table.codeHash, table.attempts)
            .where { cond }.orderBy(table.createdAt to SortOrder.DESC).limit(1).forUpdate().singleOrNull()
            ?: return@query EmailCodeVerifyResult.ExpiredOrMissing
        val rowId = row[table.id]
        if (matchesHash(row[table.codeHash])) {
            update({ table.id eq rowId }) { it[table.consumed] = true }
            EmailCodeVerifyResult.Verified(row[table.userId])
        } else {
            val next = row[table.attempts] + 1
            val exhausted = next >= maxAttempts
            update({ table.id eq rowId }) {
                it[table.attempts] = next
                if (exhausted) it[table.consumed] = true
            }
            if (exhausted) EmailCodeVerifyResult.TooManyAttempts else EmailCodeVerifyResult.Invalid
        }
    }

    suspend fun deleteById(id: Long): Int = query { deleteWhere { table.id eq id } }
    suspend fun deleteOlderThan(cutoff: Instant): Int = query { deleteWhere { table.createdAt less cutoff } }
}
