package com.anydown.downloader.service

import com.anydown.downloader.data.DriveSession
import com.anydown.downloader.data.DriveTarget
import com.anydown.downloader.domain.FormatPlanner
import com.anydown.downloader.domain.QualityPref
import com.anydown.downloader.service.DownloadBus.DriveState
import com.anydown.downloader.service.DownloadBus.Job
import com.anydown.downloader.service.DownloadBus.Request
import com.anydown.downloader.service.DownloadBus.Status
import org.json.JSONArray
import org.json.JSONObject

/** The download list as text. Free of Android imports, so it can be tested. */
object JobJson {

    /** Older finished downloads are dropped from the list. Their files stay. */
    const val MAX_JOBS = 200

    /** The end is where the error is. */
    private const val MAX_DETAIL = 2_000

    fun write(jobs: List<Job>): String {
        val room = (MAX_JOBS - jobs.count { it.isActive }).coerceAtLeast(0)
        val recent = jobs.filterNot { it.isActive }.takeLast(room).map { it.id }.toSet()
        return JSONArray(jobs.filter { it.isActive || it.id in recent }.map(::toJson)).toString()
    }

    /**
     * Jobs from the last time the app ran. Ones that were still going can't be any
     * more. [exists] tells whether a finished file is still there.
     */
    fun read(text: String, exists: (path: String) -> Boolean): List<Job> {
        val array = JSONArray(text)
        return (0 until array.length()).mapNotNull { i ->
            // One damaged entry shouldn't cost the rest.
            runCatching { settle(fromJson(array.getJSONObject(i)), exists) }.getOrNull()
        }
    }

    private fun settle(job: Job, exists: (String) -> Boolean): Job {
        val path = job.filePath?.takeIf(exists)
        return when {
            job.isActive && path != null -> job.copy(
                status = Status.DONE, percent = 100f, driveState = DriveState.FAILED,
                message = "Saved locally · Drive upload was interrupted",
            )
            job.isActive -> job.copy(
                status = Status.FAILED, filePath = null, driveState = DriveState.NONE,
                message = "Interrupted when the app closed. Tap Retry to continue.",
            )
            job.filePath != null && path == null -> job.copy(filePath = null, message = "Saved, then moved or deleted")
            else -> job
        }
    }

    private fun toJson(job: Job) = JSONObject()
        .put("id", job.id)
        .put("title", job.title)
        .put("label", job.label)
        .put("status", job.status.name)
        .putOpt("message", job.message)
        .putOpt("detail", job.detail?.takeLast(MAX_DETAIL))
        .putOpt("file", job.filePath)
        .put("drive", job.driveState.name)
        // Links are kept for as long as there's something left to do with them.
        .putOpt("request", job.request?.takeIf { job.status != Status.DONE }?.let(::toJson))
        .putOpt("drive_session", job.driveSession?.takeIf { job.driveState != DriveState.UPLOADED }?.let(::toJson))

    private fun toJson(request: Request) = JSONObject()
        .put("url", request.url)
        .put("title", request.title)
        .putOpt("quality", request.quality?.name)
        .putOpt("item", request.item)
        .putOpt("item_id", request.itemId)
        .putOpt("subtitles", request.subtitles)
        .putOpt("option", request.option?.let(::toJson))
        .putOpt("drive_target", request.drive?.let(::toJson))

    private fun toJson(target: DriveTarget) = JSONObject()
        .putOpt("account", target.accountEmail)
        .put("folder", target.folderName)
        .put("delete_local", target.deleteLocal)

    private fun toJson(session: DriveSession) = JSONObject()
        .put("address", session.address)
        .put("bytes", session.bytes)
        .putOpt("account", session.accountEmail)
        .put("folder", session.folderName)

    private fun toJson(option: FormatPlanner.Option) = JSONObject()
        .put("id", option.id)
        .put("label", option.label)
        .put("ext", option.ext)
        .put("kind", option.kind.name)
        .put("selector", option.selector)
        .putOpt("merge", option.mergeContainer)
        .putOpt("direct_url", option.directUrl)
        .putOpt("headers", option.headerBlob)
        .putOpt("audio", option.audioFormat)

    private fun JSONObject.text(key: String): String? = if (has(key)) getString(key) else null

    private fun fromJson(o: JSONObject) = Job(
        id = o.getString("id"),
        title = o.getString("title"),
        label = o.getString("label"),
        status = Status.valueOf(o.getString("status")),
        percent = if (o.getString("status") == Status.DONE.name) 100f else 0f,
        message = o.text("message"),
        detail = o.text("detail"),
        filePath = o.text("file"),
        driveState = DriveState.valueOf(o.getString("drive")),
        request = o.optJSONObject("request")?.let { r ->
            Request(
                url = r.getString("url"),
                title = r.getString("title"),
                option = r.optJSONObject("option")?.let(::optionFrom),
                quality = r.text("quality")?.let { QualityPref.fromName(it) },
                item = if (r.has("item")) r.getInt("item") else null,
                itemId = r.text("item_id"),
                subtitles = r.text("subtitles"),
                drive = r.optJSONObject("drive_target")?.let {
                    DriveTarget(it.text("account"), it.getString("folder"), it.getBoolean("delete_local"))
                },
            )
        },
        driveSession = o.optJSONObject("drive_session")?.let {
            DriveSession(it.getString("address"), it.getLong("bytes"), it.text("account"), it.getString("folder"))
        },
    )

    private fun optionFrom(o: JSONObject) = FormatPlanner.Option(
        id = o.getString("id"),
        label = o.getString("label"),
        ext = o.getString("ext"),
        sizeBytes = null,
        kind = FormatPlanner.Kind.valueOf(o.getString("kind")),
        selector = o.getString("selector"),
        mergeContainer = o.text("merge"),
        directUrl = o.text("direct_url"),
        headerBlob = o.text("headers"),
        audioFormat = o.text("audio"),
    )
}
