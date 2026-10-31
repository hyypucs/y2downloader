package com.hyypucs.y2downloader.hls

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Key resolution for HLS AES-128 key endpoints, ported from the web
 * service's l7key.py. Most endpoints return the raw 16-byte key, but
 * bunny-frame's `/v/key7` returns a JSON envelope describing a 7-layer
 * obfuscation ("Level7") that the player reverses in JS. This decodes
 * that envelope so such streams decrypt identically.
 */
object L7Key {

    fun resolveKeyBytes(raw: ByteArray): ByteArray {
        if (raw.size == 16) return raw
        val j = try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (e: Exception) {
            throw HlsException("키 응답을 해석할 수 없습니다 (${raw.size} bytes)")
        }
        if (!j.has("encrypted_key") || !j.has("layers")) {
            throw HlsException("키 응답 형식이 예상과 다릅니다")
        }
        val key = decodeL7(j)
        if (key.size != 16) throw HlsException("복원된 키 길이가 올바르지 않습니다")
        return key
    }

    private fun b64u(s: String): ByteArray {
        var t = s.replace('-', '+').replace('_', '/')
        while (t.length % 4 != 0) t += "="
        return Base64.getDecoder().decode(t)
    }

    private fun JSONArray.toIntList(): List<Int> =
        (0 until length()).map { optInt(it) }

    private fun JSONArray.toObjectList(): List<JSONObject> =
        (0 until length()).map { getJSONObject(it) }

    private fun decodeL7(j: JSONObject): ByteArray {
        val layers = j.getJSONArray("layers").toObjectList()
            .associateBy { it.getString("name") }

        // Stage 7: final XOR; padding is cut to the segment-length sum.
        val data = b64u(j.getString("encrypted_key"))
        val mask = b64u(layers.getValue("final_encrypt").getString("xor_mask"))
        val lens = layers.getValue("decoy_shuffle").getJSONArray("segment_lengths").toIntList()
        val total = lens.sum()
        val comb = ByteArray(total) { i -> (data[i].toInt() xor mask[i % mask.size].toInt()).toByte() }

        // Stage 6: split into segments, keep only the real ones.
        val parts = mutableListOf<ByteArray>()
        var off = 0
        for (n in lens) {
            parts.add(comb.copyOfRange(off, off + n))
            off += n
        }
        val chained = layers.getValue("decoy_shuffle").getJSONArray("real_positions")
            .toIntList().map { parts[it] }

        // Stage 5: XOR chain. prev becomes the head of the *cipher* segment.
        var prev = b64u(layers.getValue("xor_chain").getString("init_key"))
        val noisy = chained.map { c ->
            val out = ByteArray(c.size) { x -> (c[x].toInt() xor prev[x % prev.size].toInt()).toByte() }
            prev = c.copyOf(minOf(4, c.size))
            out
        }

        // Stage 4: noise removal + permutation restore (first byte of each).
        val p1 = layers.getValue("segment_noise").getJSONArray("perm").toIntList()
        val l3 = ByteArray(16)
        for (i in 0 until 16) {
            l3[p1[i]] = noisy[i][0]
        }

        // Stage 3: bit-rotation restore.
        val rots = layers.getValue("bit_rotate").getJSONArray("rotations").toIntList()
        val l2 = ByteArray(16)
        for (i in 0 until 16) {
            val r = rots[i % rots.size] % 8
            val b = l3[i].toInt() and 0xFF
            l2[i] = ((b ushr r) or ((b shl (8 - r)) and 0xFF)).toByte()
        }

        // Stage 2: inverse S-box.
        val inv = b64u(layers.getValue("sbox").getString("inverse_sbox"))
        val l1 = ByteArray(16) { inv[l2[it].toInt() and 0xFF] }

        // Stage 1: bit de-interleave.
        val perm = layers.getValue("bit_interleave").getJSONArray("perm").toIntList()
        val bits = IntArray(128)
        for (i in 0 until 128) {
            bits[perm[i]] = (l1[i shr 3].toInt() shr (7 - (i and 7))) and 1
        }
        val key = ByteArray(16)
        for (i in 0 until 16) {
            var v = 0
            for (k in 0 until 8) {
                v = (v shl 1) or bits[i * 8 + k]
            }
            key[i] = v.toByte()
        }
        return key
    }
}
