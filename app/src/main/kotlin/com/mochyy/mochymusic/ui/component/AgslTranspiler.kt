// translates module agsl/sksl shaders to glsl es 3.00 so android 12 and below can run them on gles without android 13's runtimeshader

package com.mochyy.mochymusic.ui.component

import androidx.compose.runtime.Immutable
import com.mochyy.mochymusic.modules.skin.ActiveSkin

/** a module shader transpiled to glsl es 3.00 for the gles fallback on android 12 and below */
@Immutable
internal data class TranspiledAgsl(
    val glsl: String,
    val declaredUniforms: Set<String>,
    val shaderInputs: List<String>,
)

internal object AgslTranspiler {

    // agsl vector/matrix/half names mapped to standard glsl es 3.00 equivalents
    private val TypeMap = mapOf(
        "float2" to "vec2",
        "float3" to "vec3",
        "float4" to "vec4",
        "half" to "float",
        "half2" to "vec2",
        "half3" to "vec3",
        "half4" to "vec4",
        "int2" to "ivec2",
        "int3" to "ivec3",
        "int4" to "ivec4",
        "uint2" to "uvec2",
        "uint3" to "uvec3",
        "uint4" to "uvec4",
        "bool2" to "bvec2",
        "bool3" to "bvec3",
        "bool4" to "bvec4",
        "short" to "int",
        "ushort" to "uint",
        "float2x2" to "mat2",
        "half2x2" to "mat2",
        "float3x3" to "mat3",
        "half3x3" to "mat3",
        "float4x4" to "mat4",
        "half4x4" to "mat4",
        "float2x3" to "mat2x3",
        "half2x3" to "mat2x3",
        "float3x2" to "mat3x2",
        "half3x2" to "mat3x2",
        "float2x4" to "mat2x4",
        "half2x4" to "mat2x4",
        "float4x2" to "mat4x2",
        "half4x2" to "mat4x2",
        "float3x4" to "mat3x4",
        "half3x4" to "mat3x4",
        "float4x3" to "mat4x3",
        "half4x3" to "mat4x3",
        "sk_FragCoord" to "_agsl_frag_coord",
    )

    /** turns an agsl shader into a glsl es 3.00 fragment shader, or null when it has no valid main entry point */
    fun transpile(source: String): TranspiledAgsl? {
        val clean = stripCommentsPreservingLines(source)
        val hasMainWithArg = findMainSignature(clean, withArg = true) != null
        val hasMainNoArg = !hasMainWithArg && findMainSignature(clean, withArg = false) != null
        if (!hasMainWithArg && !hasMainNoArg) return null

        var body = stripLayoutColor(clean)
        val declared = ActiveSkin.findDeclaredUniforms(body)
        val shaderInputsList = ArrayList<String>()
        body = rewriteUniformShaders(body, shaderInputsList)
        val shaderInputs = shaderInputsList.distinct()
        for (input in shaderInputs) {
            body = rewriteEvalCalls(body, input)
        }
        body = replaceAgslTokens(body)
        body = if (hasMainWithArg) {
            val m = findMainSignature(body, withArg = true) ?: return null
            body.replaceRange(m.start, m.end, "vec4 _agsl_main(vec2 ${m.argName})")
        } else {
            val m = findMainSignature(body, withArg = false) ?: return null
            body.replaceRange(m.start, m.end, "vec4 _agsl_main()")
        }

        val glsl = buildString(body.length + 768) {
            appendLine("#version 300 es")
            appendLine("precision highp float;")
            appendLine("uniform vec2 _u_viewport;")
            appendLine("uniform vec2 _u_coord_offset;")
            appendLine("uniform float _u_flip_y;")
            if (shaderInputs.isNotEmpty()) {
                appendLine("uniform vec2 _u_content_size;")
                appendLine("uniform float _u_content_decal;")
            }
            appendLine("vec2 _agsl_frag_coord;")
            appendLine("out vec4 _agsl_out;")
            appendLine("float saturate(float x) { return clamp(x, 0.0, 1.0); }")
            appendLine("vec2 saturate(vec2 x) { return clamp(x, 0.0, 1.0); }")
            appendLine("vec3 saturate(vec3 x) { return clamp(x, 0.0, 1.0); }")
            appendLine("vec4 saturate(vec4 x) { return clamp(x, 0.0, 1.0); }")
            appendLine("vec4 unpremul(vec4 c) { return vec4(c.rgb / max(c.a, 0.0001), c.a); }")
            if (shaderInputs.isNotEmpty()) {
                // agsl pixel coordinates grow downward while gl texture v grows upward, so flip v once here
                appendLine("vec4 _agsl_eval(sampler2D s, vec2 coord, vec2 texSize) {")
                appendLine("    vec2 sz = max(texSize, vec2(1.0));")
                appendLine("    vec2 uv = vec2(coord.x / sz.x, 1.0 - coord.y / sz.y);")
                appendLine("    if (_u_content_decal > 0.5 && (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0)) { return vec4(0.0); }")
                appendLine("    return texture(s, clamp(uv, vec2(0.0), vec2(1.0)));")
                appendLine("}")
            }
            appendLine(body)
            appendLine("void main() {")
            appendLine("    vec2 _p = vec2(gl_FragCoord.x, _u_flip_y > 0.5 ? (_u_viewport.y - gl_FragCoord.y) : gl_FragCoord.y) + _u_coord_offset;")
            appendLine("    _agsl_frag_coord = _p;")
            if (hasMainWithArg) {
                appendLine("    _agsl_out = _agsl_main(_p);")
            } else {
                appendLine("    _agsl_out = _agsl_main();")
            }
            appendLine("}")
        }
        return TranspiledAgsl(glsl = glsl, declaredUniforms = declared, shaderInputs = shaderInputs)
    }

    private fun isWordChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    private fun skipWs(s: String, start: Int): Int {
        var i = start
        while (i < s.length && s[i].isWhitespace()) i++
        return i
    }

    // keeps line breaks intact when stripping comments so shader compiler diagnostics still point near the right line
    private fun stripCommentsPreservingLines(source: String): String {
        val n = source.length
        val out = StringBuilder(n)
        var i = 0
        while (i < n) {
            val c = source[i]
            if (c == '/' && i + 1 < n) {
                val next = source[i + 1]
                if (next == '/') {
                    i += 2
                    while (i < n && source[i] != '\n') i++
                    continue
                }
                if (next == '*') {
                    val close = source.indexOf("*/", i + 2)
                    if (close >= 0) {
                        for (k in i until close + 2) {
                            out.append(if (source[k] == '\n') '\n' else ' ')
                        }
                        i = close + 2
                        continue
                    }
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun stripLayoutColor(code: String): String {
        val n = code.length
        val out = StringBuilder(n)
        var i = 0
        while (i < n) {
            if (!isWordChar(code[i])) {
                out.append(code[i])
                i++
                continue
            }
            val start = i
            while (i < n && isWordChar(code[i])) i++
            if (i - start == 6 && code.regionMatches(start, "layout", 0, 6)) {
                val open = skipWs(code, i)
                if (open < n && code[open] == '(') {
                    val colorStart = skipWs(code, open + 1)
                    if (colorStart + 5 <= n && code.regionMatches(colorStart, "color", 0, 5)) {
                        val close = skipWs(code, colorStart + 5)
                        if (close < n && code[close] == ')') {
                            i = skipWs(code, close + 1)
                            continue
                        }
                    }
                }
            }
            out.append(code, start, i)
        }
        return out.toString()
    }

    private fun rewriteUniformShaders(code: String, inputsOut: MutableList<String>): String {
        val n = code.length
        val out = StringBuilder(n)
        var i = 0
        while (i < n) {
            if (!isWordChar(code[i])) {
                out.append(code[i])
                i++
                continue
            }
            val start = i
            while (i < n && isWordChar(code[i])) i++
            if (i - start == 7 && code.regionMatches(start, "uniform", 0, 7)) {
                val ws1 = skipWs(code, i)
                if (ws1 > i) {
                    var tEnd = ws1
                    while (tEnd < n && isWordChar(code[tEnd])) tEnd++
                    if (tEnd - ws1 == 6 && code.regionMatches(ws1, "shader", 0, 6)) {
                        val ws2 = skipWs(code, tEnd)
                        if (ws2 > tEnd) {
                            var nEnd = ws2
                            while (nEnd < n && isWordChar(code[nEnd])) nEnd++
                            if (nEnd > ws2) {
                                val after = skipWs(code, nEnd)
                                if (after < n && code[after] == ';') {
                                    val name = code.substring(ws2, nEnd)
                                    inputsOut.add(name)
                                    out.append("uniform sampler2D ").append(name).append(';')
                                    i = after + 1
                                    continue
                                }
                            }
                        }
                    }
                }
            }
            out.append(code, start, i)
        }
        return out.toString()
    }

    private class MainMatch(val start: Int, val end: Int, val argName: String)

    private fun isVec4Type(s: String, start: Int, end: Int): Boolean {
        val len = end - start
        return (len == 5 && s.regionMatches(start, "half4", 0, 5)) ||
            (len == 6 && s.regionMatches(start, "float4", 0, 6)) ||
            (len == 4 && s.regionMatches(start, "vec4", 0, 4))
    }

    private fun isVec2Type(s: String, start: Int, end: Int): Boolean {
        val len = end - start
        return (len == 6 && s.regionMatches(start, "float2", 0, 6)) ||
            (len == 5 && s.regionMatches(start, "half2", 0, 5)) ||
            (len == 4 && s.regionMatches(start, "vec2", 0, 4))
    }

    private fun findMainSignature(code: String, withArg: Boolean): MainMatch? {
        val n = code.length
        var i = 0
        while (i < n) {
            if (!isWordChar(code[i])) {
                i++
                continue
            }
            val start = i
            while (i < n && isWordChar(code[i])) i++
            if (!isVec4Type(code, start, i)) continue
            val ws1 = skipWs(code, i)
            if (ws1 == i) continue
            var mEnd = ws1
            while (mEnd < n && isWordChar(code[mEnd])) mEnd++
            if (mEnd - ws1 != 4 || !code.regionMatches(ws1, "main", 0, 4)) continue
            val open = skipWs(code, mEnd)
            if (open >= n || code[open] != '(') continue
            var p = skipWs(code, open + 1)
            if (!withArg) {
                var wEnd = p
                while (wEnd < n && isWordChar(code[wEnd])) wEnd++
                if (wEnd > p) {
                    if (wEnd - p != 4 || !code.regionMatches(p, "void", 0, 4)) continue
                    p = skipWs(code, wEnd)
                }
                if (p < n && code[p] == ')') return MainMatch(start, p + 1, "")
            } else {
                var tEnd = p
                while (tEnd < n && isWordChar(code[tEnd])) tEnd++
                if (tEnd - p == 2 && code.regionMatches(p, "in", 0, 2)) {
                    val afterIn = skipWs(code, tEnd)
                    if (afterIn == tEnd) continue
                    p = afterIn
                    tEnd = p
                    while (tEnd < n && isWordChar(code[tEnd])) tEnd++
                }
                if (!isVec2Type(code, p, tEnd)) continue
                val wsArg = skipWs(code, tEnd)
                if (wsArg == tEnd) continue
                var aEnd = wsArg
                while (aEnd < n && isWordChar(code[aEnd])) aEnd++
                if (aEnd == wsArg) continue
                val close = skipWs(code, aEnd)
                if (close < n && code[close] == ')') {
                    return MainMatch(start, close + 1, code.substring(wsArg, aEnd))
                }
            }
        }
        return null
    }

    // replaces whole-word agsl identifiers while leaving member swizzles like .half or compound names untouched
    private fun replaceAgslTokens(code: String): String {
        val out = StringBuilder(code.length + 64)
        var i = 0
        val n = code.length
        while (i < n) {
            val c = code[i]
            if (c.isLetter() || c == '_') {
                val start = i
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) i++
                val token = code.substring(start, i)
                val afterDot = start > 0 && code[start - 1] == '.'
                val mapped = if (afterDot) null else TypeMap[token]
                out.append(mapped ?: token)
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun findNextEvalCall(code: String, sampler: String, fromIndex: Int): Pair<Int, Int>? {
        val n = code.length
        var pos = fromIndex
        while (pos < n) {
            val idx = code.indexOf(sampler, pos)
            if (idx < 0) return null
            val boundaryBefore = idx == 0 || !isWordChar(code[idx - 1])
            val afterSampler = idx + sampler.length
            val boundaryAfter = afterSampler >= n || !isWordChar(code[afterSampler])
            if (boundaryBefore && boundaryAfter) {
                val dot = skipWs(code, afterSampler)
                if (dot < n && code[dot] == '.') {
                    val evalStart = skipWs(code, dot + 1)
                    if (evalStart + 4 <= n && code.regionMatches(evalStart, "eval", 0, 4)) {
                        val openParen = skipWs(code, evalStart + 4)
                        if (openParen < n && code[openParen] == '(') {
                            return idx to openParen
                        }
                    }
                }
            }
            pos = idx + 1
        }
        return null
    }

    // rewrites `<name>.eval(arg)` with balanced parentheses so nested expressions like `content.eval(p + offset * (1.0 + s))` stay intact
    private fun rewriteEvalCalls(code: String, sampler: String): String {
        val out = StringBuilder(code.length + 64)
        var cursor = 0
        while (cursor < code.length) {
            val found = findNextEvalCall(code, sampler, cursor)
            if (found == null) {
                out.append(code, cursor, code.length)
                break
            }
            val (matchStart, openParen) = found
            out.append(code, cursor, matchStart)
            var depth = 1
            var pos = openParen + 1
            var topComma = -1
            while (pos < code.length && depth > 0) {
                when (code[pos]) {
                    '(' -> depth++
                    ')' -> depth--
                    ',' -> if (depth == 1 && topComma < 0) topComma = pos
                }
                if (depth > 0) pos++
            }
            if (depth != 0) {
                // unbalanced parens: leave untouched so the glsl compiler reports the real syntax error
                out.append(code, matchStart, code.length)
                break
            }
            val rawArgs = code.substring(openParen + 1, pos)
            val rewrittenArgs = rewriteEvalCalls(rawArgs, sampler)
            val coordExpr = if (topComma >= 0) {
                val relComma = topComma - (openParen + 1)
                val first = rewriteEvalCalls(rawArgs.substring(0, relComma), sampler)
                val second = rewriteEvalCalls(rawArgs.substring(relComma + 1), sampler)
                "vec2($first, $second)"
            } else {
                rewrittenArgs
            }
            out.append("_agsl_eval(").append(sampler).append(", ").append(coordExpr).append(", _u_content_size)")
            cursor = pos + 1
        }
        return out.toString()
    }
}
