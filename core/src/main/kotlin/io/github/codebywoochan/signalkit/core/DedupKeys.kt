package io.github.codebywoochan.signalkit.core

import java.security.MessageDigest

/**
 * Hashes the canonical input of a dedup key.
 *
 * Dedup keys are stored on disk, so a keyed hash (for example an HMAC whose key lives in the
 * Android Keystore) is preferred: it stops anyone with the database from confirming a guessed
 * message by hashing it.
 */
public fun interface KeyHasher {
    public fun hash(input: String): String
}

/**
 * Unkeyed SHA-256. Fine for tests and as a library default, but short templated messages are
 * easy to brute-force from an unkeyed hash, so apps should use a keyed [KeyHasher] instead.
 */
public object Sha256Hasher : KeyHasher {
    override fun hash(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).toHex()
}

/** Lowercase hex encoding, two characters per byte. */
public fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/**
 * Technical deduplication keys: the same source message yields the same key.
 *
 * The collection path (realtime, history import, recovery) is deliberately left out, so a
 * message seen by several paths is stored once. Deciding whether an SMS and a push notification
 * describe the same real-world event is a domain concern and is not attempted here.
 *
 * Keys are persisted. Any change to the key format must bump the `v1` version tag and document
 * the effect on stored data, otherwise old and new keys silently stop matching.
 */
public object DedupKeys {
    private const val VERSION = "v1"

    /** Hash of the canonicalized title and body. Used as the content part of [push] keys. */
    public fun contentHash(hasher: KeyHasher, title: String?, body: String): String =
        hasher.hash("C|$VERSION|${TextNormalizer.canonical(title)}\n${TextNormalizer.canonical(body)}")

    /**
     * SMS key: sender, service-center timestamp and body.
     *
     * The timestamp is truncated to seconds so that `SmsMessage.timestampMillis` (realtime) and
     * the provider's `date_sent` column (history import) produce the same key. Two identical
     * purchases in a row still get distinct keys because their timestamps or bodies differ.
     *
     * @param normalizedSender output of [SenderNormalizer.normalize]; reduced with
     *   [SenderNormalizer.dedupForm] so keys stay identical to those of earlier versions.
     */
    public fun sms(hasher: KeyHasher, normalizedSender: String, sentTimeMillis: Long, body: String): String =
        hasher.hash("SMS|$VERSION|${SenderNormalizer.dedupForm(normalizedSender)}|${sentTimeMillis / 1000}|${TextNormalizer.canonical(body)}")

    /**
     * Push key: package, notification key, post time and [contentHash].
     *
     * Re-reading an active notification during recovery yields the same post time and therefore
     * the same key. An update or repost under the same notification key yields a new key; the
     * resulting event is told apart by its [EventType].
     */
    public fun push(hasher: KeyHasher, packageName: String, notificationKey: String, postTime: Long, contentHash: String): String =
        hasher.hash("PUSH|$VERSION|$packageName|$notificationKey|$postTime|$contentHash")

    /** Key for [signal], using the same scheme as the SDK storage. */
    public fun of(hasher: KeyHasher, signal: RawSignal): String = when (signal.sourceType) {
        SourceType.SMS -> sms(hasher, signal.sender.orEmpty(), signal.eventTime, signal.body)
        SourceType.PUSH -> push(
            hasher, signal.sourcePackage.orEmpty(), signal.notificationKey ?: "id:${signal.notificationId}", signal.eventTime,
            contentHash(hasher, signal.title, signal.body),
        )
    }
}
