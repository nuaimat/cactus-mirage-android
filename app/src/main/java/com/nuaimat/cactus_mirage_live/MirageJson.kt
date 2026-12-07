package com.nuaimat.cactus_mirage_live

import org.json.JSONObject

/** Parses cactus_describe() JSON: objects[{id,name,bbox(0..1000),score,mask?}],
 *  text[{string,bbox,score}], scene{setting,background,style,...}, relations, reasoning. */
object MirageJson {

    data class MirageResult(
        val objects: List<OverlayView.Obj>,
        val texts: List<OverlayView.Txt>,
        val sceneSummary: String,
        val relationSummary: String,
        val reasoning: String
    )

    fun empty(): MirageResult = MirageResult(emptyList(), emptyList(), "", "", "")

    private fun parseBox(j: JSONObject): FloatArray {
        val box = floatArrayOf(0f, 0f, 1000f, 1000f)
        j.optJSONArray("bbox")?.let { b ->
            if (b.length() >= 4) {
                box[0] = b.getDouble(0).toFloat()
                box[1] = b.getDouble(1).toFloat()
                box[2] = b.getDouble(2).toFloat()
                box[3] = b.getDouble(3).toFloat()
            }
        }
        return box
    }

    private fun parsePolygons(j: JSONObject): List<FloatArray> {
        val masks = ArrayList<FloatArray>(2)
        j.optJSONArray("mask")?.let { m ->
            for (i in 0 until m.length()) {
                val poly = m.optJSONArray(i) ?: continue
                val fa = FloatArray(poly.length())
                for (k in 0 until poly.length()) fa[k] = poly.getDouble(k).toFloat()
                masks.add(fa)
            }
        }
        return masks
    }

    fun parse(json: String): MirageResult {
        val root = JSONObject(json)

        val objects = ArrayList<OverlayView.Obj>()
        root.optJSONArray("objects")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                objects.add(
                    OverlayView.Obj(
                        o.optInt("id", i),
                        o.optString("name", "?"),
                        o.optDouble("score", 0.0),
                        parseBox(o),
                        parsePolygons(o)
                    )
                )
            }
        }

        val texts = ArrayList<OverlayView.Txt>()
        root.optJSONArray("text")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                texts.add(OverlayView.Txt(t.optString("string", ""), parseBox(t)))
            }
        }

        val sb = StringBuilder()
        root.optJSONObject("scene")?.let { s ->
            val keys = s.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (sb.isNotEmpty()) sb.append("  ·  ")
                sb.append(k).append(": ").append(s.optString(k))
            }
        }
        val sceneSummary = sb.toString()

        val rs = StringBuilder()
        root.optJSONArray("relations")?.let { arr ->
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                if (rs.isNotEmpty()) rs.append("  ·  ")
                rs.append("#").append(r.optInt("subject")).append(" ")
                  .append(r.optString("predicate")).append(" #")
                  .append(r.optInt("object"))
            }
        }

        return MirageResult(objects, texts, sceneSummary, rs.toString(), root.optString("reasoning", ""))
    }
}
