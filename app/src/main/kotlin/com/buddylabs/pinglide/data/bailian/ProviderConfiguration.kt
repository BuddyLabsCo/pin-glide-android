package com.buddylabs.pinglide.data.bailian

import com.buddylabs.pinglide.generated.http.model.ModelConfiguration
import com.buddylabs.pinglide.generated.http.model.ModelCredential
import java.time.Instant
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

internal fun ModelCredential.validate(now: Instant) {
    require(credential.apiKey.isNotBlank())
    require(Instant.parse(credential.expiresAt).minusSeconds(30).isAfter(now))
    require(configuration.provider == "bailian")
    require(configuration.region == "cn-beijing")
    configuration.endpoint()
    require(configuration.model.isNotBlank())
}

internal fun ModelConfiguration.endpoint(): HttpUrl {
    val base = baseUrl.toHttpUrl()
    require(base.isHttps && base.port == 443)
    require(base.username.isEmpty() && base.password.isEmpty())
    require(base.query == null && base.fragment == null)
    require(
        base.host == "dashscope.aliyuncs.com" ||
            base.host.endsWith(".cn-beijing.maas.aliyuncs.com")
    )
    require(base.encodedPath.trimEnd('/') == "/compatible-mode/v1")
    return base.newBuilder().encodedPath("/compatible-mode/v1/chat/completions").build()
}
