package local.xfer

import java.security.KeyPairGenerator
import java.util.Base64
import org.json.JSONObject

fun main() {
    repeat(2) {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        repeat(2) { index ->
            val nonce = index.toString().repeat(64)
            println(JSONObject().put("v", 2)
                .put("key", Base64.getEncoder().encodeToString(pair.public.encoded))
                .put("proof", phoneProof(pair.private, "a".repeat(64), nonce)))
        }
    }
}
