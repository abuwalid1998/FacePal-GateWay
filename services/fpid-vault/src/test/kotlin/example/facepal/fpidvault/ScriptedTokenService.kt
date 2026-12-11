package example.facepal.fpidvault

import example.facepal.common.Ids
import example.facepal.fpidvault.cards.TokenCard
import example.facepal.fpidvault.cards.TokenService
import example.facepal.fpidvault.cards.TokenServiceUnavailable
import example.facepal.fpidvault.cards.Tokenised
import java.util.concurrent.ConcurrentHashMap

/** The token service, scripted per test: remembers keys as the real one does. */
class ScriptedTokenService : TokenService {
    @Volatile var down = false

    @Volatile var refuse: Tokenised.Refused? = null
    val byKey = ConcurrentHashMap<String, TokenCard>()
    val deleted: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    val tenants = ConcurrentHashMap<String, String>()

    fun reset() {
        down = false
        refuse = null
    }

    override fun tokenise(tenantId: String, fpid: String, scheme: String, payload: String, idempotencyKey: String): Tokenised {
        if (down) throw TokenServiceUnavailable("down")
        refuse?.let { return it }
        val card =
            byKey.computeIfAbsent(idempotencyKey) {
                TokenCard(Ids.new("ctr"), scheme, if (scheme == "visa") "1111" else "4444", "ACTIVE", "2029-11")
            }
        tenants[card.cardRef] = tenantId
        return Tokenised.Linked(card)
    }

    override fun delete(tenantId: String, cardRef: String, idempotencyKey: String): Boolean {
        if (down) return false
        if (tenants[cardRef] == tenantId) deleted.add(cardRef)
        return true
    }
}
