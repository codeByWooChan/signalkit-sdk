package io.github.codebywoochan.signalkit.storage

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import io.github.codebywoochan.signalkit.rules.Rule
import io.github.codebywoochan.signalkit.rules.RuleJson
import io.github.codebywoochan.signalkit.rules.RuleValidator
import io.github.codebywoochan.signalkit.rules.StoragePolicy
import io.github.codebywoochan.signalkit.rules.ValidationIssue
import java.util.concurrent.ConcurrentHashMap

/** Thrown by [RuleRepository.save] when a rule fails validation. [issues] lists every problem found. */
public class RuleValidationException(public val issues: List<ValidationIssue>) :
    IllegalArgumentException(issues.joinToString("\n") { "${it.path}: ${it.message}" })

/** One saved version of a rule, with its decoded definition. */
public data class RuleVersion(val ruleId: Long, val version: Int, val createdAt: Long, val rule: Rule)

/**
 * Stores user-defined collection rules.
 *
 * The pipeline reads enabled rules from the database for every event, so changes take effect
 * immediately without restarting anything. Every save records the definition in the version
 * history, which is kept even after the rule is deleted.
 *
 * Rules whose stored definition can no longer be decoded are skipped rather than evaluated.
 */
public class RuleRepository internal constructor(private val db: SignalDatabase, private val clock: () -> Long = System::currentTimeMillis) {
    private val dao = db.rules()
    private val decoded = ConcurrentHashMap<Long, Rule>()

    public fun observeRules(): Flow<List<Rule>> = dao.observeAll().map { list -> list.mapNotNull(::toRule) }
    public fun observeStats(todayStart: Long): Flow<List<RuleStat>> = dao.observeStats(todayStart)

    public suspend fun allRules(): List<Rule> = dao.all().mapNotNull(::toRule)
    public suspend fun enabledRules(): List<Rule> = dao.enabled().mapNotNull(::toRule)
    public suspend fun get(id: Long): Rule? = dao.get(id)?.let(::toRule)

    /**
     * Inserts a new rule (`id == 0`) as version 1, or updates an existing one and increments its
     * version. The name is trimmed.
     *
     * @return the saved rule with its assigned id and version.
     * @throws RuleValidationException if the rule is invalid. The ENCRYPTED storage policy is
     *   currently always rejected.
     * @throws IllegalArgumentException if [rule] has an id that does not exist.
     */
    public suspend fun save(rule: Rule): Rule {
        val issues = RuleValidator.validate(rule)
        if (issues.isNotEmpty()) throw RuleValidationException(issues)
        val now = clock()
        val json = RuleJson.encode(rule.definition)
        return db.withTransaction {
            val saved = if (rule.id == 0L) {
                val id = dao.insert(
                    RuleEntity(0, rule.name.trim(), rule.enabled, 1, rule.storagePolicy.name, json, RuleJson.FORMAT_VERSION, now, now),
                )
                rule.copy(id = id, name = rule.name.trim(), version = 1)
            } else {
                val old = dao.get(rule.id) ?: throw IllegalArgumentException("Rule not found: ${rule.id}")
                val next = old.copy(
                    name = rule.name.trim(), enabled = rule.enabled, version = old.version + 1,
                    storagePolicy = rule.storagePolicy.name, definitionJson = json, formatVersion = RuleJson.FORMAT_VERSION, updatedAt = now,
                )
                dao.update(next)
                rule.copy(name = next.name, version = next.version)
            }
            dao.insertVersion(
                RuleVersionEntity(saved.id, saved.version, saved.name, saved.storagePolicy.name, json, RuleJson.FORMAT_VERSION, now),
            )
            saved
        }
    }

    /**
     * Adds [rule] as a new rule unless a rule with the same (trimmed) name exists. Intended for
     * registering a host app's default rules; safe to call on every start.
     *
     * An existing rule with that name is left untouched even if the user edited it. Matching is by
     * name only, so a default rule the user deleted or renamed will be added again.
     *
     * @return the new rule, or `null` if one with the same name already exists.
     */
    public suspend fun saveIfAbsent(rule: Rule): Rule? =
        if (dao.all().any { it.name == rule.name.trim() }) null else save(rule.copy(id = 0))

    /** Copies a rule as a new, disabled rule named `"<name> (copy)"`. Returns `null` if [id] does not exist. */
    public suspend fun duplicate(id: Long): Rule? {
        val r = get(id) ?: return null
        return save(r.copy(id = 0, name = r.name + " (copy)", enabled = false, version = 1))
    }

    public fun observeVersions(ruleId: Long): Flow<List<RuleVersion>> =
        dao.observeVersions(ruleId).map { list -> list.mapNotNull(::toVersion) }

    public suspend fun version(ruleId: Long, version: Int): RuleVersion? = dao.version(ruleId, version)?.let(::toVersion)

    /**
     * Restores the name, storage policy and definition of an earlier version. This is saved as a
     * new version; history is not rewritten. Returns `null` if the rule or version does not exist.
     */
    public suspend fun restore(ruleId: Long, version: Int): Rule? {
        val v = version(ruleId, version) ?: return null
        val current = get(ruleId) ?: return null
        return save(current.copy(name = v.rule.name, storagePolicy = v.rule.storagePolicy, definition = v.rule.definition))
    }

    public suspend fun setEnabled(id: Long, enabled: Boolean): Unit = dao.setEnabled(id, enabled, clock())

    /** Deletes a rule along with its matches and extracted values. Events themselves and the version history are kept. */
    public suspend fun delete(id: Long) {
        dao.delete(id); decoded.remove(id)
    }

    private fun toVersion(v: RuleVersionEntity): RuleVersion? = try {
        RuleVersion(
            v.ruleId, v.version, v.createdAt,
            Rule(v.ruleId, v.name, true, v.version, policyOf(v.storagePolicy), RuleJson.decode(v.definitionJson)),
        )
    } catch (e: Exception) {
        null
    }

    private fun policyOf(s: String) = runCatching { StoragePolicy.valueOf(s) }.getOrDefault(StoragePolicy.EXTRACTED_ONLY)

    private fun toRule(e: RuleEntity): Rule? {
        decoded[e.id]?.let { if (it.version == e.version && it.enabled == e.enabled) return it }
        val rule = try {
            Rule(e.id, e.name, e.enabled, e.version, policyOf(e.storagePolicy), RuleJson.decode(e.definitionJson))
        } catch (ex: Exception) {
            return null // Never evaluate a rule that can't be decoded.
        }
        decoded[e.id] = rule
        return rule
    }
}
