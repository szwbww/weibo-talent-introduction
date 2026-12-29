package com.weibo.talentintroduction.mcp

import com.nimbusds.oauth2.sdk.pkce.CodeChallenge
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.auth.service.AuthService
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import javax.servlet.ServletContext
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

const val CLIENT = "qingfei-gemini"
const val OWNER = MailReadOnlyPolicy.ADMIN_USERNAME
const val ACCESS_TTL_SECONDS = 43200L
const val REFRESH_TTL_SECONDS = 2592000L
const val ACCESS_GRACE_SECONDS = 300L
val permissions = listOf("expert.read", "mail.read", "knowledge.read", "draft.preview", "triage.write")
private val random = SecureRandom()
fun nonce(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
fun now() = Instant.now().epochSecond
class OAuthFailure(val error: String) : RuntimeException()
data class Grant(val id: String, val scopes: Set<String>)
data class Consent(val state: String, val challenge: String, val scopes: String, val expires: Long)

@Service
@ConditionalOnProperty(name = ["qingfei-mcp.enabled"], havingValue = "true")
class McpGrants(
    private val db: JdbcTemplate,
    private val users: AuthService,
    @Value("\${qingfei-mcp.origin}") val origin: String,
    @Value("\${qingfei-mcp.redirect-uri}") val callback: String,
    @Value("\${talent-introduction.auth.enabled:true}") authEnabled: Boolean,
    servletContext: ServletContext,
    @Value("\${qingfei-mcp.public-path:}") publicPath: String
) {
    // Browser Origin never includes the WAR context. Only trusted deployment settings define public URLs.
    val basePath = (publicPath.ifEmpty { servletContext.contextPath }).removeSuffix("/")
    val issuer = origin + basePath
    val resource = "$issuer/mcp"
    val metadataUrl = "$issuer/.well-known/oauth-protected-resource/mcp"

    init {
        require(basePath.matches(Regex("(/[A-Za-z0-9_-]+)*"))) { "Invalid MCP public path" }
        require(authEnabled && URI(origin).let { it.scheme == "https" && it.host != null && origin == "https://${it.rawAuthority}" && it.userInfo == null })
        require(URI(callback).let { it.scheme == "https" && it.host != null && it.userInfo == null && it.fragment == null && it.query == null })
    }

    fun active() = users.findUser(OWNER)?.mustChangePassword == false

    fun audit(event: String) {
        db.update("INSERT INTO mcp_audit(event_at,event_type,owner_name) VALUES (?,?,?)", now(), event, OWNER)
    }

    fun status() = db.queryForList("SELECT event_type,event_at FROM mcp_audit ORDER BY id DESC LIMIT 20")
    fun registered() = db.queryForList("SELECT client_id FROM mcp_client WHERE client_id=?", CLIENT).isNotEmpty()
    fun connected() = db.queryForList("SELECT grant_id FROM mcp_grant WHERE client_id=? AND valid_until>? AND access_hash IS NOT NULL AND resource_url=? AND redirect_uri=?", CLIENT, now(), resource, callback).isNotEmpty()

    @Transactional
    fun rotate(): String {
        val secret = nonce()
        db.update("DELETE FROM mcp_client WHERE client_id=?", CLIENT)
        db.update("INSERT INTO mcp_client(client_id,secret_hash,updated_at) VALUES (?,?,?)", CLIENT, digest(secret), now())
        revokeAll()
        audit("client.rotated")
        return secret
    }

    @Transactional
    fun revokeAll() {
        db.update("DELETE FROM mcp_grant WHERE client_id=?", CLIENT)
        audit("grants.revoked")
    }

    private fun authenticate(secret: String) {
        val hash = db.queryForList("SELECT secret_hash FROM mcp_client WHERE client_id=? FOR UPDATE", String::class.java, CLIENT).singleOrNull()
        if (hash == null || !MessageDigest.isEqual(hash.toByteArray(), digest(secret).toByteArray())) throw OAuthFailure("invalid_client")
    }

    @Transactional
    fun issue(consent: Consent): String {
        require(active() && consent.expires > now() && registered())
        val code = nonce()
        db.update("DELETE FROM mcp_grant WHERE valid_until<=?", now())
        db.update("""INSERT INTO mcp_grant(grant_id,client_id,owner_name,resource_url,redirect_uri,scopes,challenge,code_hash,valid_until,created_at)
            VALUES (?,?,?,?,?,?,?,?,?,?)""", digest(nonce()), CLIENT, OWNER, resource, callback,
            consent.scopes, consent.challenge, digest(code), now()+120, now())
        audit("consent.accepted")
        return code
    }

    @Transactional
    fun exchange(secret: String, params: Map<String,String>): Map<String,Any> {
        authenticate(secret)
        if (!active()) throw OAuthFailure("invalid_grant")
        if (params["resource"]?.let { it != resource } == true) throw OAuthFailure("invalid_target")
        val code = when(params["grant_type"]) {
            "authorization_code" -> true
            "refresh_token" -> false
            else -> throw OAuthFailure("unsupported_grant_type")
        }
        val field = if (code) "code_hash" else "refresh_hash"
        val token = params[if (code) "code" else "refresh_token"] ?: throw OAuthFailure("invalid_request")
        val row = db.queryForList("""SELECT grant_id,challenge,scopes,access_hash,access_until FROM mcp_grant WHERE $field=?
            AND client_id=? AND owner_name=? AND resource_url=? AND redirect_uri=? AND valid_until>? FOR UPDATE""",
            digest(token), CLIENT, OWNER, resource, callback, now()).singleOrNull() ?: throw OAuthFailure("invalid_grant")
        if (code) {
            val verifier = params["code_verifier"].orEmpty()
            if (params["redirect_uri"] != callback || !verifier.matches(Regex("[a-zA-Z0-9._~-]{43,128}")) ||
                CodeChallenge.compute(CodeChallengeMethod.S256, CodeVerifier(verifier)).value != row["challenge"])
                throw OAuthFailure("invalid_grant")
        }
        val scope = row["scopes"].toString()
        if (params["scope"]?.split(" ")?.toSet()?.let { it != scope.split(" ").toSet() } == true)
            throw OAuthFailure("invalid_scope")
        val ts = now()
        val access = nonce()
        val refresh = if (code) nonce() else token
        if (code) {
            db.update("""UPDATE mcp_grant SET code_hash=NULL,prev_access_hash=NULL,prev_access_until=0,
                access_hash=?,refresh_hash=?,access_until=?,valid_until=? WHERE grant_id=?""",
                digest(access), digest(refresh), ts + ACCESS_TTL_SECONDS, ts + REFRESH_TTL_SECONDS, row["grant_id"])
        } else {
            val oldAccessHash = row["access_hash"] as? String
            val oldAccessUntil = (row["access_until"] as? Number)?.toLong() ?: 0L
            val graceUntil = if (oldAccessHash != null && oldAccessUntil > ts) minOf(oldAccessUntil, ts + ACCESS_GRACE_SECONDS) else 0L
            val prevHash = if (graceUntil > ts) oldAccessHash else null
            db.update("""UPDATE mcp_grant SET prev_access_hash=?,prev_access_until=?,
                access_hash=?,access_until=?,valid_until=? WHERE grant_id=?""",
                prevHash, graceUntil, digest(access), ts + ACCESS_TTL_SECONDS, ts + REFRESH_TTL_SECONDS, row["grant_id"])
        }
        audit(if (code) "token.issued" else "token.refreshed")
        return mapOf("access_token" to access, "refresh_token" to refresh, "expires_in" to ACCESS_TTL_SECONDS,
            "scope" to scope, "token_type" to "Bearer")
    }

    @Transactional
    fun revoke(secret: String, token: String) {
        authenticate(secret)
        val hash = digest(token)
        db.update("DELETE FROM mcp_grant WHERE client_id=? AND (access_hash=? OR prev_access_hash=? OR refresh_hash=?)",
            CLIENT, hash, hash, hash)
        audit("token.revoked")
    }

    fun bearer(token: String): Grant? {
        val hash = digest(token)
        val ts = now()
        val row = db.queryForList("""SELECT grant_id,scopes FROM mcp_grant WHERE
            ((access_hash=? AND access_until>?) OR (prev_access_hash=? AND prev_access_until>?))
            AND valid_until>? AND owner_name=? AND resource_url=? AND redirect_uri=? AND client_id=?""",
            hash, ts, hash, ts, ts, OWNER, resource, callback, CLIENT).singleOrNull() ?: return null
        return if (active()) Grant(row["grant_id"].toString(), row["scopes"].toString().split(" ").toSet()) else null
    }

    fun authorized(id: String) = db.queryForList("""SELECT grant_id FROM mcp_grant WHERE grant_id=? AND owner_name=?
        AND valid_until>? AND resource_url=? AND redirect_uri=? AND access_hash IS NOT NULL""",
        id, OWNER, now(), resource, callback).isNotEmpty()
}
