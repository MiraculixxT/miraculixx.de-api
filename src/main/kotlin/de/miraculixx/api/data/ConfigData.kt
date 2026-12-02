package de.miraculixx.api.data

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

@Serializable
data class APIKeys(
    val ig_key: String = "<key>",
    val ig_id: String = "<id>",
    val cf_key: String = "<key>",
    val md_key: String = "<key>"
)

@Serializable
data class DatabaseCredentials(
    val user: String = "<user>",
    val password: String = "<password>",
    val url: String = "<url>"
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class DatabaseConfig(
    val instant_gaming: DatabaseCredentials = DatabaseCredentials(),
    /** Shared by every metrics project, tables are prefixed per project. Old configs still name it veinminer */
    @JsonNames("veinminer") val metrics: DatabaseCredentials = DatabaseCredentials()
)
