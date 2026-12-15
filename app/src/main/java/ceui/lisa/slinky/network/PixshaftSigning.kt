package ceui.lisa.slinky.network

import okhttp3.RequestBody
import okio.Buffer
import okio.ByteString

/** Sign the exact bytes Retrofit will send, including JSON escaping and field order. */
internal fun RequestBody.pixshaftSignature(key: String): String {
    val buffer = Buffer()
    writeTo(buffer)
    return buffer.readByteString().pixshaftSignature(key)
}

internal fun ByteString.pixshaftSignature(key: String): String =
    hmacSha256(ByteString.encodeUtf8(key)).hex()
