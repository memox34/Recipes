package tr.tarifdefteri

import android.content.Context
import android.net.Uri
import androidx.room.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Entity(tableName = "recipes")
data class Recipe(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val localName: String = "",
    val region: String = "",
    val category: String = "",
    val portions: String = "",
    val source: String = "",
    val notes: String = "",
    val ingredients: String = "",
    val steps: String = "",
    val draft: Boolean = false,
    val photo: String = ""
)

@Dao
interface RecipeDao {
    @Query("SELECT * FROM recipes ORDER BY name")
    fun observe(): Flow<List<Recipe>>

    @Query("SELECT * FROM recipes")
    suspend fun all(): List<Recipe>

    @Upsert
    suspend fun save(recipe: Recipe)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMissing(recipes: List<Recipe>): List<Long>
}

@Database(entities = [Recipe::class], version = 1, exportSchema = false)
abstract class RecipeDatabase : RoomDatabase() {
    abstract fun recipes(): RecipeDao
}

class RecipeRepository(private val context: Context) {
    private val dao = Room.databaseBuilder(context, RecipeDatabase::class.java, "recipes.db")
        .build().recipes()
    private val settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val photos = File(context.filesDir, "photos")
    val recipes = dao.observe()

    var defaultRegion: String
        get() = settings.getString("region", "Hatay").orEmpty()
        set(value) { settings.edit().putString("region", value).apply() }

    suspend fun seed() = withContext(Dispatchers.IO) {
        if (!settings.getBoolean("seeded", false)) {
            val seed = context.assets.open("hatay.json").bufferedReader().use { it.readText() }
            dao.insertMissing(listOf(decode(JSONObject(seed))))
            settings.edit().putBoolean("seeded", true).apply()
        }
    }

    fun photoFile(name: String) = File(photos, name)

    suspend fun save(recipe: Recipe, selectedPhoto: Uri?) = withContext(Dispatchers.IO) {
        val newFile = selectedPhoto?.let { photoFile(UUID.randomUUID().toString()) }
        try {
            if (newFile != null) {
                photos.mkdirs()
                requireNotNull(context.contentResolver.openInputStream(requireNotNull(selectedPhoto))).use { input ->
                    newFile.outputStream().use { input.copyTo(it) }
                }
            }
            dao.save(recipe.copy(photo = newFile?.name ?: recipe.photo))
            if (newFile != null && recipe.photo.isNotEmpty()) photoFile(recipe.photo).delete()
        } catch (error: Exception) {
            newFile?.delete()
            throw error
        }
    }

    suspend fun exportBackup(uri: Uri) = withContext(Dispatchers.IO) {
        val entries = dao.all()
        val manifest = JSONObject().put("version", 1)
            .put("recipes", JSONArray(entries.map(::encode)))
        val output = requireNotNull(context.contentResolver.openOutputStream(uri, "wt"))
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("recipes.json"))
            zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            entries.map { it.photo }.filter { it.isNotEmpty() }.distinct().forEach { name ->
                zip.putNextEntry(ZipEntry("photos/$name"))
                photoFile(name).inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    suspend fun importBackup(uri: Uri): Int = withContext(Dispatchers.IO) {
        val staged = mutableMapOf<String, File>()
        var manifest: JSONObject? = null
        var totalBytes = 0L
        try {
            val input = requireNotNull(context.contentResolver.openInputStream(uri))
            ZipInputStream(input).use { zip ->
                val buffer = ByteArray(8192)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    require(!entry.isDirectory)
                    val name = entry.name.removePrefix("photos/")
                    val isManifest = entry.name == "recipes.json"
                    val destination = if (isManifest) {
                        require(manifest == null)
                        File.createTempFile("manifest-", ".json", context.cacheDir)
                    } else {
                        require(entry.name.startsWith("photos/") && name.matches(photoName))
                        require(name !in staged)
                        photos.mkdirs()
                        photoFile(UUID.randomUUID().toString()).also { staged[name] = it }
                    }
                    try {
                        destination.outputStream().use { output ->
                            var entryBytes = 0L
                            while (true) {
                                val count = zip.read(buffer)
                                if (count < 0) break
                                totalBytes += count
                                entryBytes += count
                                require(totalBytes <= 256L * 1024 * 1024)
                                require(!isManifest || entryBytes <= 8L * 1024 * 1024)
                                output.write(buffer, 0, count)
                            }
                        }
                        if (isManifest) manifest = JSONObject(destination.readText())
                    } finally {
                        if (isManifest) destination.delete()
                    }
                    zip.closeEntry()
                    require(staged.size <= 5000)
                }
            }
            val document = requireNotNull(manifest)
            require(document.getInt("version") == 1)
            val items = document.getJSONArray("recipes")
            val existing = dao.all().associateBy { it.id }
            val candidates = mutableListOf<Recipe>()
            val ids = mutableSetOf<String>()
            for (index in 0 until items.length()) {
                val recipe = decode(items.getJSONObject(index))
                require(recipe.id.isNotBlank() && ids.add(recipe.id))
                val photo = if (recipe.photo.isEmpty()) "" else staged.getValue(recipe.photo).name
                val current = existing[recipe.id]
                if (current != null && current == recipe.copy(photo = current.photo) && recipe.photo == current.photo) {
                    continue
                }
                val id = if (current == null) recipe.id else UUID.randomUUID().toString()
                candidates += recipe.copy(id = id, photo = photo)
            }
            val results = dao.insertMissing(candidates)
            val retained = candidates.zip(results).filter { it.second != -1L }.map { it.first.photo }.toSet()
            staged.values.filter { it.name !in retained }.forEach { it.delete() }
            results.count { it != -1L }
        } catch (error: Exception) {
            staged.values.forEach { it.delete() }
            throw error
        }
    }

    private fun encode(recipe: Recipe) = JSONObject()
        .put("id", recipe.id).put("name", recipe.name).put("localName", recipe.localName)
        .put("region", recipe.region).put("category", recipe.category).put("portions", recipe.portions)
        .put("source", recipe.source).put("notes", recipe.notes)
        .put("ingredients", recipe.ingredients).put("steps", recipe.steps)
        .put("draft", recipe.draft).put("photo", recipe.photo)

    private fun decode(json: JSONObject) = Recipe(
        id = json.getString("id"),
        name = json.getString("name"),
        localName = json.optString("localName"),
        region = json.optString("region"),
        category = json.optString("category"),
        portions = json.optString("portions"),
        source = json.optString("source"),
        notes = json.optString("notes"),
        ingredients = json.optString("ingredients"),
        steps = json.optString("steps"),
        draft = json.optBoolean("draft"),
        photo = json.optString("photo")
    )

    private companion object {
        val photoName = Regex("[a-f0-9-]{36}")
    }
}
