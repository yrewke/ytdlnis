package com.deniscerri.ytdl.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.preference.PreferenceManager
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.deniscerri.ytdl.App
import com.deniscerri.ytdl.database.DBManager
import com.deniscerri.ytdl.database.enums.DownloadType
import com.deniscerri.ytdl.util.FileUtil
import com.deniscerri.ytdl.util.NotificationUtil
import com.deniscerri.ytdl.util.extractors.ytdlp.YTDLPUtil
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Fetches title, description, transcripts and comments of one video into a single JSON file */
class TextPackWorker(
    private val context: Context,
    workerParams: WorkerParameters
) : YTDLPCoroutineWorker(context, workerParams) {
    override suspend fun runWork(): Result {
        val url = inputData.getString("url") ?: return Result.failure()
        val notificationUtil = NotificationUtil(App.instance)
        val id = System.currentTimeMillis()
        val notification = notificationUtil.createDefaultWorkerNotification()
        if (Build.VERSION.SDK_INT >= 33) {
            setForegroundAsync(ForegroundInfo(id.toInt(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
        } else {
            setForegroundAsync(ForegroundInfo(id.toInt(), notification))
        }

        val workDir = File(FileUtil.getCachePath(context), "textpack_$id")
        val outDir = File(workDir, "out").apply { mkdirs() }
        try {
            YTDLPUtil(context, DBManager.getInstance(context).commandTemplateDao).writeTextPackFiles(url, workDir)
            val infoFile = File(workDir, "pack.info.json")
            if (!infoFile.exists()) {
                notificationUtil.createDownloadErrored(id, url, "yt-dlp returned no data", null, context.resources)
                return Result.failure()
            }

            val info = JSONObject(infoFile.readText())
            val title = info.optString("title", "video")
            val pack = buildPack(info, workDir.listFiles { f -> f.name.endsWith(".vtt") }.orEmpty().sortedBy { it.name })
            val fileName = title.replace(Regex("[\\\\/:*?\"<>|\\n]"), "_").take(100) + ".textpack.json"
            File(outDir, fileName).writeText(pack.toString(1))

            val dest = PreferenceManager.getDefaultSharedPreferences(context)
                .getString("command_path", FileUtil.getDefaultCommandPath())!!
            val paths = FileUtil.moveFile(outDir, context, dest, false) {}
            notificationUtil.createDownloadFinished(id, title, DownloadType.command, paths, context.resources)
            return Result.success()
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun buildPack(info: JSONObject, vttFiles: List<File>): JSONObject {
        val video = JSONObject()
        listOf(
            "title", "channel", "uploader", "upload_date", "duration_string", "view_count", "like_count",
            "comment_count", "webpage_url", "extractor_key", "tags", "categories", "chapters"
        ).forEach { key -> info.opt(key)?.let { video.put(key, it) } }

        val manualSubs = info.optJSONObject("subtitles")
        val transcripts = JSONArray()
        vttFiles.forEach { file ->
            val lang = file.name.removePrefix("pack.").removeSuffix(".vtt")
            val segments = parseVtt(file.readText())
            transcripts.put(JSONObject().apply {
                put("lang", lang)
                put("auto_generated", manualSubs?.has(lang) != true)
                put("text", segments.joinToString(" ") { it.third })
                put("segments", JSONArray(segments.map { (start, end, text) ->
                    JSONObject().put("start", start).put("end", end).put("text", text)
                }))
            })
        }

        // yt-dlp gives a flat list where replies point to their parent id
        val byId = LinkedHashMap<String, JSONObject>()
        val roots = JSONArray()
        val raw = info.optJSONArray("comments") ?: JSONArray()
        for (i in 0 until raw.length()) {
            val c = raw.getJSONObject(i)
            val comment = JSONObject().apply {
                put("author", c.optString("author"))
                put("text", c.optString("text"))
                put("likes", c.optLong("like_count", 0))
                put("timestamp", c.optLong("timestamp", 0))
                put("is_uploader", c.optBoolean("author_is_uploader"))
                put("is_pinned", c.optBoolean("is_pinned"))
                put("replies", JSONArray())
            }
            byId[c.optString("id")] = comment
            val parent = byId[c.optString("parent")]
            if (parent != null) parent.getJSONArray("replies").put(comment) else roots.put(comment)
        }

        return JSONObject().apply {
            put(
                "_note_for_ai",
                "Large file. Do not read it in full. Load it with code (any language) and query only what you need. " +
                    "Schema: video{title,channel,upload_date,duration_string,view_count,like_count,webpage_url,tags,chapters,...}, " +
                    "description, transcripts[{lang,auto_generated,text,segments[{start,end,text}]}], " +
                    "comments[{author,text,likes,timestamp,is_uploader,is_pinned,replies[...]}], meta. " +
                    "Counts: ${transcripts.length()} transcripts, ${byId.size} comments."
            )
            put("video", video)
            put("description", info.optString("description"))
            put("transcripts", transcripts)
            put("comments", roots)
            put("meta", JSONObject().apply {
                put("fetched_at", System.currentTimeMillis() / 1000)
                put("source_url", info.optString("webpage_url"))
                put("comments_fetched", byId.size)
            })
        }
    }

    companion object {
        /** Cue text without tags, skipping lines repeated by rolling auto captions */
        fun parseVtt(vtt: String): List<Triple<String, String, String>> {
            val segments = mutableListOf<Triple<String, String, String>>()
            var last = ""
            vtt.split(Regex("\\r?\\n\\r?\\n")).forEach { block ->
                val lines = block.lines()
                val timing = lines.indexOfFirst { it.contains("-->") }
                if (timing < 0) return@forEach
                val start = lines[timing].substringBefore("-->").trim()
                val end = lines[timing].substringAfter("-->").trim().substringBefore(" ")
                lines.drop(timing + 1)
                    .map { it.replace(Regex("<[^>]*>"), "").trim() }
                    .filter { it.isNotEmpty() && it != last }
                    .forEach {
                        last = it
                        segments.add(Triple(start, end, it))
                    }
            }
            return segments
        }
    }
}
