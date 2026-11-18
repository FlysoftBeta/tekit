package app.tekit.mitm

object BuiltinMitm {
    val routes = RouteTable(
        listOf(
            Route("example.com", "/ok", RouteAction.Mock(200, "application/json; charset=utf-8", """{"code":200}""")),
            Route("reject.example.com", "/reject", RouteAction.Reject),
            Route("example.com", "/echo", RouteAction.Handler("echo") { request ->
                val body = buildString {
                    appendLine("${request.method} ${request.target}")
                    for ((name, value) in request.headers) {
                        appendLine("$name: $value")
                    }
                }
                MitmResponse(200, listOf("Content-Type" to "text/plain; charset=utf-8"), body.toByteArray())
            }),
        ),
    )

    val certs = listOf(
        CertEntry("example.com", "certs/example.com.pem"),
        CertEntry("*.example.com", "certs/example.com.pem"),
    )
    val defaultCert = "certs/default.pem"
}
