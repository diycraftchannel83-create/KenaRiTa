package com.winsmediatama.kenari.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp
import java.security.MessageDigest

@Keep
@IgnoreExtraProperties
data class FirestoreBird(
    @DocumentId val id: String = "",
    val userId: String = "",
    val ringId: String = "",
    val name: String = "",
    val sex: String = "Belum diketahui",
    val hatchDate: Long? = null,
    val breed: String = "",
    val colorMutation: String = "",
    val origin: String = "",
    val fatherRingId: String? = null,
    val motherRingId: String? = null,
    val photoUri: String? = null,
    val photoBase64: String? = null,
    val notes: String = "",
    val category: String = "INDUKAN",
    val cage: String = "",
    val clientCreatedAt: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class FirestoreBreedingAlarm(
    @DocumentId val id: String = "",
    val userId: String = "",
    val eggDate: Long = 0L,
    val fatherRingId: String = "",
    val motherRingId: String = "",
    val note: String = "",
    val clientCreatedAt: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

fun toFirestoreDocId(raw: String): String {
    val trimmed = raw.trim()
    val sanitized = trimmed.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        .replace(Regex("_+"), "_")
        .trim('_')
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(trimmed.toByteArray(Charsets.UTF_8))
        .take(4)
        .joinToString("") { "%02x".format(it) }
    val base = if (sanitized.isEmpty()) "doc" else sanitized.take(100)
    return if (sanitized == trimmed && trimmed.length in 1..128) trimmed else "${base}_$digest"
}
