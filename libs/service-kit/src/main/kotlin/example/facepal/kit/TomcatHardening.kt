package example.facepal.kit

import org.apache.catalina.connector.Request
import org.apache.catalina.connector.Response
import org.apache.catalina.valves.ValveBase

/**
 * Tomcat answers some requests itself, before any servlet filter runs: a malformed
 * URI (finding W4-01) is refused in the connector and the error page comes from the
 * host. This engine valve sits in front of all of that, so those answers also say
 * nosniff. HardeningFilter sets the same header again for everything else.
 */
class NosniffValve : ValveBase(true) {
    override fun invoke(request: Request, response: Response) {
        response.setHeader("X-Content-Type-Options", "nosniff")
        next.invoke(request, response)
    }
}
