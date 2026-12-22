package example.facepal.transactionengine.gateway

import example.facepal.kit.ApiProblem
import example.facepal.transactionengine.bank.BankConnector
import example.facepal.transactionengine.bank.BankMessage
import example.facepal.transactionengine.bank.BankUnavailable
import example.facepal.transactionengine.bank.MessagesNotOffered
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * gateway-v1 `getPaymentMessages` (TX-05, ADR-0075): the ISO 20022 messages of a bank's payment,
 * asked of that bank's connector on each read. FacePal keeps no copy, so what the bank's staff see
 * is what the bank's own system logged. A card payment has none.
 */
class MessageTrail(private val jdbc: JdbcClient, private val bank: BankConnector) {
    fun read(tenant: String, id: String, limit: Int, cursor: String?): Map<String, Any?> {
        if (limit !in 1..500) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "limit is 1 to 500")
        val from =
            when {
                cursor == null -> 0
                CURSOR.matches(cursor) -> cursor.toInt()
                else -> throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "unknown cursor")
            }
        val rail =
            jdbc
                .sql("SELECT rail FROM payments WHERE id = :id AND tenant_id = :t")
                .param("id", id)
                .param("t", tenant)
                .query(String::class.java)
                .optional()
                .orElseThrow { ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment at this bank") }
        val all =
            try {
                if (rail == "card") emptyList() else bank.messages(tenant, id).orEmpty()
            } catch (e: MessagesNotOffered) {
                throw ApiProblem(HttpStatus.NOT_IMPLEMENTED, "MESSAGES_NOT_OFFERED", "the bank's system does not list its messages")
            } catch (e: BankUnavailable) {
                throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "BANK_UNAVAILABLE", "the bank connector did not answer; try again")
            }
        val page = all.drop(from).take(limit)
        return mapOf("items" to page.map(::view), "next_cursor" to (from + limit).takeIf { it < all.size }?.toString())
    }

    private fun view(m: BankMessage) = linkedMapOf(
        "type" to m.type,
        "direction" to m.direction,
        "timestamp" to m.timestamp,
        "status_code" to m.statusCode,
        "formatted" to formatted(m.rawXml),
        "raw_xml" to m.rawXml,
    ).filterValues { it != null }

    companion object {
        private val CURSOR = Regex("[0-9]{1,6}")
        private const val DEEPEST = 40

        /**
         * The message as nested objects: elements by local name, repeated ones as a list, attributes
         * under `@name` with the text under `value`. Null when it is not XML; the raw text still shows.
         */
        internal fun formatted(xml: String): Map<String, Any>? = try {
            val root = builder().parse(InputSource(StringReader(xml))).documentElement
            mapOf(root.name() to content(root, 0))
        } catch (e: Exception) {
            null // never log the message or the parser's words: both can quote an account
        }

        private fun content(e: Element, depth: Int): Any {
            require(depth < DEEPEST) { "too deep" }
            val attributes =
                (0 until e.attributes.length).map {
                    e.attributes.item(it)
                }.filter { it.namespaceURI != XMLConstants.XMLNS_ATTRIBUTE_NS_URI }
            val children = generateSequence(e.firstChild) { it.nextSibling }.filterIsInstance<Element>().toList()
            if (children.isEmpty() && attributes.isEmpty()) return e.textContent.trim()
            val out = linkedMapOf<String, Any>()
            attributes.forEach { out["@" + it.name()] = it.nodeValue }
            if (children.isEmpty()) out["value"] = e.textContent.trim()
            children.groupBy { it.name() }.forEach { (name, same) ->
                out[name] = same.map { content(it, depth + 1) }.let { it.singleOrNull() ?: it }
            }
            return out
        }

        private fun Node.name() = localName ?: nodeName

        /** No DTD, so no entity: a bank's message can neither read a file nor grow in memory. */
        private fun builder() = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isXIncludeAware = false
            isExpandEntityReferences = false
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().apply { setErrorHandler(null) }
    }
}
