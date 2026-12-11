package example.facepal.reconciliation

import org.postgresql.PGConnection
import org.springframework.jdbc.datasource.DataSourceUtils
import java.io.ByteArrayOutputStream
import javax.sql.DataSource

/**
 * PostgreSQL `COPY ... FROM STDIN (FORMAT csv)` on the caller's transaction's connection, fed
 * row by row: a million rows load in seconds without holding them in memory. Values are already
 * checked by [Parsers] (no commas, quotes or line breaks); null is written as an empty field.
 */
class Copier(private val ds: DataSource) {
    fun copy(table: String, columns: List<String>, rows: Sequence<List<String?>>): Long {
        val con = DataSourceUtils.getConnection(ds)
        try {
            val copy = con.unwrap(
                PGConnection::class.java,
            ).copyAPI.copyIn("COPY $table (${columns.joinToString()}) FROM STDIN WITH (FORMAT csv)")
            try {
                val buf = ByteArrayOutputStream(1 shl 16)
                var n = 0L
                for (r in rows) {
                    require(r.size == columns.size)
                    r.forEachIndexed { i, v ->
                        if (i > 0) buf.write(','.code)
                        if (v != null) buf.write(v.toByteArray())
                    }
                    buf.write('\n'.code)
                    n++
                    if (buf.size() >= 1 shl 16) {
                        copy.writeToCopy(buf.toByteArray(), 0, buf.size())
                        buf.reset()
                    }
                }
                if (buf.size() > 0) copy.writeToCopy(buf.toByteArray(), 0, buf.size())
                copy.endCopy()
                return n
            } finally {
                if (copy.isActive) copy.cancelCopy()
            }
        } finally {
            DataSourceUtils.releaseConnection(con, ds)
        }
    }
}
