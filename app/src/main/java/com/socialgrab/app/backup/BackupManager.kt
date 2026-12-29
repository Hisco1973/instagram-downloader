package com.socialgrab.app.backup

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.socialgrab.app.BuildConfig
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.AppDatabase
import com.socialgrab.app.data.CategoryEntity
import com.socialgrab.app.data.ContentEntity
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.data.ContentType
import com.socialgrab.app.data.Platform
import com.socialgrab.app.net.InstagramSession
import com.socialgrab.app.net.ThreadsSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * v1.1.35 (richiesta di Ale: "TUTTO DI TUTTO DEVE SALVARE E RICONOSCERE SE
 * IMPORTO"): backup completo dell'app in un unico file .sgbackup (uno zip
 * con nome nostro, inconfondibile).
 *
 * Dentro:
 * - manifest.json: firma del formato, versione, data, conteggi. E' quello
 *   che fa RICONOSCERE il file all'import;
 * - posts.json: TUTTO l'archivio, campo per campo: didascalie, autori,
 *   like, categorie, metodo di download, metodi falliti e ANCHE gli
 *   errori dei post falliti;
 * - categories.json: tutte le categorie, anche quelle vuote;
 * - settings.json: TUTTE le preferenze dell'app, file per file, chiave per
 *   chiave, con il tipo salvato accanto;
 * - session.json: sessioni Instagram e Threads (chi ha il file ha le
 *   sessioni: non girarlo in giro);
 * - files/: le foto, i video e le miniature VERI dell'archivio interno.
 *
 * Regola d'oro dell'import (la "virgola" di Ale): prima si VALIDA tutto
 * il file, campo per campo; solo dopo si tocca qualcosa, e il database
 * viene modificato in UNA transazione: o entra tutto o non entra niente.
 * Un file corrotto viene rifiutato con l'errore scritto chiaro, mai
 * importato a meta'.
 */
object BackupManager {

    const val FORMAT = "socialgrab-backup"
    const val VERSION = 1

    class BackupException(message: String) : Exception(message)

    /** Un post del backup: TUTTI i campi del database, piu' i percorsi relativi. */
    class BackupPost(
        val id: Long,
        val originalUrl: String,
        val platform: Platform,
        val contentType: ContentType,
        val status: ContentStatus,
        val caption: String,
        val author: String,
        val postedAt: String,
        val likes: Long,
        val localPaths: List<String>,
        val localPathsRel: List<String>,
        val thumbnailPath: String?,
        val thumbnailRel: String?,
        val savedToGallery: Boolean,
        val savedToDownloads: Boolean,
        val viaExternal: Boolean,
        val errorMessage: String?,
        val createdAt: Long,
        val categories: List<String>,
        val method: String,
        val failedMethods: List<String>,
        val failedItems: List<String>,
        val accountUsed: Boolean
    )

    class BackupCategory(val name: String, val createdAt: Long)

    class BackupSetting(val key: String, val type: String, val value: Any)

    class BackupSettingsFile(val name: String, val entries: List<BackupSetting>)

    class ParsedBackup(
        val appVersion: String,
        val createdAt: Long,
        val posts: List<BackupPost>,
        val categories: List<BackupCategory>,
        val settingsFiles: List<BackupSettingsFile>,
        val instagramCookies: String?,
        val instagramUsername: String?,
        val threadsCookies: String?
    )

    // ---------------------------------------------------------- EXPORT

    suspend fun export(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val dao = AppDatabase.get(appContext).contentDao()
        val posts = dao.getAllOnce()
        val categories = dao.getAllCategoriesOnce()
        val filesDir = appContext.filesDir
        val fileList = mutableListOf<File>()
        File(filesDir, "media").takeIf { it.exists() }?.let { collectFiles(it, fileList) }
        File(filesDir, "thumbs").takeIf { it.exists() }?.let { collectFiles(it, fileList) }
        var totalBytes = 0L
        fileList.forEach { totalBytes += it.length() }

        val resolver = appContext.contentResolver
        val out = resolver.openOutputStream(uri)
            ?: throw BackupException("Impossibile scrivere il file di backup")
        ZipOutputStream(BufferedOutputStream(out)).use { zip ->
            fun writeText(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }

            val manifest = JSONObject()
                .put("format", FORMAT)
                .put("version", VERSION)
                .put("appVersion", BuildConfig.VERSION_NAME)
                .put("createdAt", System.currentTimeMillis())
                .put("posts", posts.size)
                .put("categories", categories.size)
                .put("files", fileList.size)
                .put("bytes", totalBytes)
            writeText("manifest.json", manifest.toString())

            val postsArr = JSONArray()
            for (p in posts) {
                postsArr.put(postToJson(p, filesDir))
            }
            writeText("posts.json", postsArr.toString())

            val catsArr = JSONArray()
            for (c in categories) {
                catsArr.put(JSONObject().put("name", c.name).put("createdAt", c.createdAt))
            }
            writeText("categories.json", catsArr.toString())

            writeText("settings.json", settingsToJson(appContext).toString())

            val ig = InstagramSession.get(appContext)
            val th = ThreadsSession.get(appContext)
            val sess = JSONObject()
            val igO = JSONObject()
            ig.rawCookies()?.let { igO.put("cookies", it) }
            ig.username()?.let { igO.put("username", it) }
            sess.put("instagram", igO)
            val thO = JSONObject()
            th.rawCookies()?.let { thO.put("cookies", it) }
            sess.put("threads", thO)
            writeText("session.json", sess.toString())

            for (f in fileList) {
                val rel = relativize(filesDir, f.absolutePath) ?: continue
                zip.putNextEntry(ZipEntry("files/" + rel))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        val message = "Backup creato: " + posts.size + " post, " + categories.size +
            " categorie, " + fileList.size + " file (" + (totalBytes / 1024 / 1024) + " MB)"
        AppLogger.log("BACKUP", message)
        message
    }

    private fun postToJson(p: ContentEntity, filesDir: File): JSONObject {
        val rels = p.localPaths.mapNotNull { relativize(filesDir, it) }
        return JSONObject()
            .put("id", p.id)
            .put("originalUrl", p.originalUrl)
            .put("platform", p.platform.name)
            .put("contentType", p.contentType.name)
            .put("status", p.status.name)
            .put("caption", p.caption)
            .put("author", p.author)
            .put("postedAt", p.postedAt)
            .put("likes", p.likes)
            .put("localPaths", JSONArray(p.localPaths))
            .put("localPathsRel", JSONArray(rels))
            .put("thumbnailPath", p.thumbnailPath ?: JSONObject.NULL)
            .put("thumbnailRel", p.thumbnailPath?.let { relativize(filesDir, it) } ?: JSONObject.NULL)
            .put("savedToGallery", p.savedToGallery)
            .put("savedToDownloads", p.savedToDownloads)
            .put("viaExternal", p.viaExternal)
            .put("errorMessage", p.errorMessage ?: JSONObject.NULL)
            .put("createdAt", p.createdAt)
            .put("categories", JSONArray(p.categories))
            .put("method", p.method)
            .put("failedMethods", JSONArray(p.failedMethods))
            // v1.1.74: anche i falliti del profilo e il flag "account usato"
            .put("failedItems", JSONArray(p.failedItems))
            .put("accountUsed", p.accountUsed)
    }

    private fun settingsToJson(appContext: Context): JSONObject {
        val prefsDir = File(appContext.filesDir.parentFile, "shared_prefs")
        val skip = listOf("instagram_session", "threads_session")
        val names = (prefsDir.listFiles()?.filter { it.name.endsWith(".xml") }
            ?: emptyList()).map { it.name.removeSuffix(".xml") }.filter { it !in skip }
        val filesArr = JSONArray()
        for (name in names) {
            val all = runCatching {
                appContext.getSharedPreferences(name, Context.MODE_PRIVATE).all
            }.getOrNull() ?: continue
            val entries = JSONArray()
            for ((k, v) in all) {
                val e = JSONObject().put("key", k)
                when (v) {
                    is String -> e.put("type", "string").put("value", v)
                    is Boolean -> e.put("type", "boolean").put("value", v)
                    is Int -> e.put("type", "int").put("value", v)
                    is Long -> e.put("type", "long").put("value", v)
                    is Float -> e.put("type", "float").put("value", v)
                    else -> continue
                }
                entries.put(e)
            }
            filesArr.put(JSONObject().put("name", name).put("entries", entries))
        }
        return JSONObject().put("files", filesArr)
    }

    // ---------------------------------------------------------- IMPORT

    /** Legge e VALIDA tutto il backup SENZA toccare niente. */
    suspend fun parse(context: Context, uri: Uri): ParsedBackup = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val ins = appContext.contentResolver.openInputStream(uri)
            ?: throw BackupException("File non leggibile")
        var manifestOk = false
        var appVersion = ""
        var createdAt = 0L
        var posts: List<BackupPost> = emptyList()
        var categories: List<BackupCategory> = emptyList()
        var settingsFiles: List<BackupSettingsFile> = emptyList()
        var igCookies: String? = null
        var igUser: String? = null
        var thCookies: String? = null
        ZipInputStream(BufferedInputStream(ins)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                when (entry.name) {
                    "manifest.json" -> {
                        val m = JSONObject(readEntryText(zip))
                        if (m.optString("format") != FORMAT) {
                            throw BackupException("Questo file non e' un backup di SocialGrab")
                        }
                        val v = m.optInt("version", 0)
                        if (v < 1 || v > VERSION) {
                            throw BackupException("Versione del backup non supportata: " + v)
                        }
                        manifestOk = true
                        appVersion = m.optString("appVersion", "")
                        createdAt = m.optLong("createdAt", 0L)
                    }
                    "posts.json" -> posts = parsePosts(JSONArray(readEntryText(zip)))
                    "categories.json" -> categories = parseCategories(JSONArray(readEntryText(zip)))
                    "settings.json" -> settingsFiles = parseSettings(JSONObject(readEntryText(zip)))
                    "session.json" -> {
                        val s = JSONObject(readEntryText(zip))
                        val igO = s.optJSONObject("instagram")
                        if (igO != null) {
                            igCookies = igO.optString("cookies").takeIf { it.isNotEmpty() }
                            igUser = igO.optString("username").takeIf { it.isNotEmpty() }
                        }
                        val thO = s.optJSONObject("threads")
                        if (thO != null) {
                            thCookies = thO.optString("cookies").takeIf { it.isNotEmpty() }
                        }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        if (!manifestOk) {
            throw BackupException("File non riconosciuto: manca il manifest del backup")
        }
        ParsedBackup(appVersion, createdAt, posts, categories, settingsFiles, igCookies, igUser, thCookies)
    }

    private fun readEntryText(zip: ZipInputStream): String =
        zip.readBytes().toString(Charsets.UTF_8)

    private fun parsePosts(arr: JSONArray): List<BackupPost> {
        val out = mutableListOf<BackupPost>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
                ?: throw BackupException("Post " + i + " del backup non valido")
            try {
                val localPaths = mutableListOf<String>()
                val lp = o.getJSONArray("localPaths")
                for (j in 0 until lp.length()) localPaths.add(lp.getString(j))
                val rels = mutableListOf<String>()
                if (o.has("localPathsRel")) {
                    val lr = o.getJSONArray("localPathsRel")
                    for (j in 0 until lr.length()) rels.add(lr.getString(j))
                }
                val cats = mutableListOf<String>()
                val ca = o.getJSONArray("categories")
                for (j in 0 until ca.length()) cats.add(ca.getString(j))
                val failed = mutableListOf<String>()
                val fm = o.getJSONArray("failedMethods")
                for (j in 0 until fm.length()) failed.add(fm.getString(j))
                // v1.1.74: nei backup vecchi non ci sono: default vuoto/false
                val failedItems = mutableListOf<String>()
                if (o.has("failedItems")) {
                    val fi = o.getJSONArray("failedItems")
                    for (j in 0 until fi.length()) failedItems.add(fi.getString(j))
                }
                val accountUsed = o.optBoolean("accountUsed", false)
                out.add(
                    BackupPost(
                        id = o.getLong("id"),
                        originalUrl = o.getString("originalUrl"),
                        platform = Platform.valueOf(o.getString("platform")),
                        contentType = ContentType.valueOf(o.getString("contentType")),
                        status = ContentStatus.valueOf(o.getString("status")),
                        caption = o.optString("caption", ""),
                        author = o.optString("author", ""),
                        postedAt = o.optString("postedAt", ""),
                        likes = o.optLong("likes", 0L),
                        localPaths = localPaths,
                        localPathsRel = rels,
                        thumbnailPath = if (o.isNull("thumbnailPath")) null else o.optString("thumbnailPath"),
                        thumbnailRel = if (o.isNull("thumbnailRel")) null else o.optString("thumbnailRel"),
                        savedToGallery = o.optBoolean("savedToGallery", false),
                        savedToDownloads = o.optBoolean("savedToDownloads", false),
                        viaExternal = o.optBoolean("viaExternal", false),
                        errorMessage = if (o.isNull("errorMessage")) null else o.optString("errorMessage"),
                        createdAt = o.optLong("createdAt", 0L),
                        categories = cats,
                        method = o.optString("method", ""),
                        failedMethods = failed,
                        failedItems = failedItems,
                        accountUsed = accountUsed
                    )
                )
            } catch (e: BackupException) {
                throw e
            } catch (e: Exception) {
                throw BackupException("Post " + i + " del backup non valido: " + (e.message ?: e.javaClass.simpleName))
            }
        }
        return out
    }

    private fun parseCategories(arr: JSONArray): List<BackupCategory> {
        val out = mutableListOf<BackupCategory>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: throw BackupException("Categoria " + i + " corrotta")
            val name = o.optString("name")
            if (name.isBlank()) throw BackupException("Categoria " + i + " senza nome")
            out.add(BackupCategory(name, o.optLong("createdAt", System.currentTimeMillis())))
        }
        return out
    }

    private fun parseSettings(root: JSONObject): List<BackupSettingsFile> {
        val out = mutableListOf<BackupSettingsFile>()
        val filesArr = root.optJSONArray("files") ?: return out
        for (i in 0 until filesArr.length()) {
            val f = filesArr.optJSONObject(i)
                ?: throw BackupException("Impostazioni corrotte alla voce " + i)
            val name = f.optString("name")
            if (name.isBlank()) throw BackupException("Nome preferenze mancante nel backup")
            val entriesArr = f.optJSONArray("entries") ?: JSONArray()
            val entries = mutableListOf<BackupSetting>()
            for (j in 0 until entriesArr.length()) {
                val e = entriesArr.optJSONObject(j)
                    ?: throw BackupException("Impostazione corrotta in " + name)
                val key = e.optString("key")
                val type = e.optString("type")
                if (key.isBlank()) throw BackupException("Chiave impostazione mancante in " + name)
                val value: Any = when (type) {
                    "string" -> e.optString("value", "")
                    "boolean" -> e.optBoolean("value", false)
                    "int" -> e.optInt("value", 0)
                    "long" -> e.optLong("value", 0L)
                    "float" -> e.optDouble("value", 0.0).toFloat()
                    else -> throw BackupException("Tipo impostazione sconosciuto: " + type)
                }
                entries.add(BackupSetting(key, type, value))
            }
            out.add(BackupSettingsFile(name, entries))
        }
        return out
    }

    /** I post del backup che esistono gia' nell'archivio (stesso URL). */
    suspend fun findDuplicates(context: Context, backup: ParsedBackup): List<BackupPost> =
        withContext(Dispatchers.IO) {
            val existing = AppDatabase.get(context.applicationContext).contentDao()
                .getAllOnce().map { it.originalUrl }.toHashSet()
            backup.posts.filter { existing.contains(it.originalUrl) }
        }

    /**
     * Applica il backup: file, database (UNA transazione), impostazioni e
     * sessioni. decisions: URL -> true (sovrascrivi) / false (salta) per i
     * duplicati; i post non duplicati entrano sempre.
     */
    suspend fun apply(
        context: Context,
        uri: Uri,
        backup: ParsedBackup,
        decisions: Map<String, Boolean>
    ): String = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val db = AppDatabase.get(appContext)
        val dao = db.contentDao()
        val filesDir = appContext.filesDir

        // 1) FILE: ripristinati tutti (idempotente: sovrascrive le copie esistenti)
        var fileCount = 0
        runCatching {
            val ins = appContext.contentResolver.openInputStream(uri) ?: return@runCatching
            ZipInputStream(BufferedInputStream(ins)).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (name.startsWith("files/") && !name.endsWith("/")) {
                        val rel = name.removePrefix("files/")
                        if (!rel.contains("..")) {
                            val dest = File(filesDir, rel)
                            dest.parentFile?.mkdirs()
                            dest.outputStream().use { zip.copyTo(it) }
                            fileCount++
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }

        // 2) DATABASE: una transazione sola, o tutto o niente
        var inserted = 0
        var overwritten = 0
        var skipped = 0
        db.withTransaction {
            val existingByUrl = HashMap<String, ContentEntity>()
            val existingIds = HashSet<Long>()
            for (e in dao.getAllOnce()) {
                existingByUrl[e.originalUrl] = e
                existingIds.add(e.id)
            }
            for (p in backup.posts) {
                val existing = existingByUrl[p.originalUrl]
                if (existing == null) {
                    val idToUse = if (existingIds.contains(p.id)) 0L else p.id
                    val newId = dao.insert(p.toEntity(idToUse, filesDir))
                    existingIds.add(newId)
                    inserted++
                } else {
                    val overwrite = decisions[p.originalUrl] == true
                    if (overwrite) {
                        dao.update(p.toEntity(existing.id, filesDir))
                        overwritten++
                    } else {
                        skipped++
                    }
                }
            }
            for (c in backup.categories) {
                dao.insertCategory(CategoryEntity(c.name, c.createdAt))
            }
        }

        // 3) IMPOSTAZIONI: ogni chiave con il suo tipo
        for (f in backup.settingsFiles) {
            val p = appContext.getSharedPreferences(f.name, Context.MODE_PRIVATE)
            val ed = p.edit()
            for (s in f.entries) {
                when (s.type) {
                    "string" -> ed.putString(s.key, s.value as String)
                    "boolean" -> ed.putBoolean(s.key, s.value as Boolean)
                    "int" -> ed.putInt(s.key, s.value as Int)
                    "long" -> ed.putLong(s.key, s.value as Long)
                    "float" -> ed.putFloat(s.key, s.value as Float)
                }
            }
            ed.apply()
        }

        // 4) SESSIONI
        if (backup.instagramCookies != null) {
            InstagramSession.get(appContext).restore(backup.instagramCookies, backup.instagramUsername)
        }
        if (backup.threadsCookies != null) {
            ThreadsSession.get(appContext).saveWebCookies(backup.threadsCookies)
        }

        val message = "Import completato: " + inserted + " nuovi, " + overwritten +
            " sovrascritti, " + skipped + " saltati, " + fileCount + " file ripristinati"
        AppLogger.log("BACKUP", message)
        message
    }

    private fun BackupPost.toEntity(id: Long, filesDir: File): ContentEntity {
        val paths = if (localPathsRel.isNotEmpty()) {
            localPathsRel.map { File(filesDir, it).absolutePath }
        } else {
            localPaths
        }
        val thumb = if (thumbnailRel != null) {
            File(filesDir, thumbnailRel).absolutePath
        } else {
            thumbnailPath
        }
        return ContentEntity(
            id = id,
            originalUrl = originalUrl,
            platform = platform,
            contentType = contentType,
            status = status,
            caption = caption,
            author = author,
            postedAt = postedAt,
            likes = likes,
            localPaths = paths,
            thumbnailPath = thumb,
            savedToGallery = savedToGallery,
            savedToDownloads = savedToDownloads,
            viaExternal = viaExternal,
            errorMessage = errorMessage,
            createdAt = createdAt,
            categories = categories,
            method = method,
            failedMethods = failedMethods,
            failedItems = failedItems,
            accountUsed = accountUsed
        )
    }

    private fun collectFiles(dir: File, out: MutableList<File>) {
        dir.listFiles()?.forEach { f ->
            if (f.isDirectory) collectFiles(f, out) else if (f.isFile) out.add(f)
        }
    }

    /** Percorso relativo a filesDir, o null se il file sta fuori. */
    private fun relativize(base: File, path: String): String? {
        val abs = File(path).absolutePath
        val prefix = base.absolutePath + File.separator
        return if (abs.startsWith(prefix)) abs.removePrefix(prefix) else null
    }
}
