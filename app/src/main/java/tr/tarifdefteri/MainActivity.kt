package tr.tarifdefteri

import android.app.Application
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val model by viewModels<RecipeViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF894629),
                    background = Color(0xFFFFF8EE),
                    surface = Color(0xFFFFF8EE),
                    surfaceVariant = Color(0xFFF2E4D5),
                    onSurface = Color(0xFF2B211B)
                )
            ) {
                RecipeApp(model)
            }
        }
    }
}

class RecipeViewModel(application: Application) : AndroidViewModel(application) {
    val repository = RecipeRepository(application)
    val recipes = repository.recipes.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    var region by mutableStateOf(repository.defaultRegion)
        private set
    var selectedId by mutableStateOf<String?>(null)
    var editor by mutableStateOf<Recipe?>(null)
    var selectedPhoto by mutableStateOf<Uri?>(null)
    var settings by mutableStateOf(false)
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)

    init {
        perform("Başlangıç tarifi yüklenemedi.") { repository.seed() }
    }

    fun openEditor(recipe: Recipe) {
        selectedPhoto = null
        editor = recipe
    }

    fun save(draft: Boolean) {
        val recipe = editor ?: return
        if (!draft && (recipe.name.isBlank() || recipe.region.isBlank() ||
                recipe.ingredients.isBlank() || recipe.steps.isBlank())) {
            message = "Tarifi tamamlamak için adını, yöresini, malzemelerini ve yapılışını girin."
            return
        }
        val photo = selectedPhoto
        perform("Tarif kaydedilemedi.") {
            repository.save(recipe.copy(name = recipe.name.trim(), region = recipe.region.trim(),
                category = recipe.category.trim(), draft = draft), photo)
            selectedId = recipe.id
            editor = null
            selectedPhoto = null
            message = if (draft) "Taslak kaydedildi." else "Tarif kaydedildi."
        }
    }

    fun setDefaultRegion(value: String) {
        repository.defaultRegion = value.trim()
        region = repository.defaultRegion
        message = "Varsayılan yöre kaydedildi."
    }

    fun export(uri: Uri) = perform("Yedek dosyası oluşturulamadı.") {
        repository.exportBackup(uri)
        message = "Yedek oluşturuldu."
    }

    fun restore(uri: Uri) = perform("Yedek açılamadı. Tarif Defteri ZIP dosyasını seçin.") {
        val count = repository.importBackup(uri)
        message = "$count tarif içe aktarıldı."
    }

    private fun perform(errorMessage: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                message = errorMessage
            } finally {
                busy = false
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecipeApp(model: RecipeViewModel) {
    val recipes by model.recipes.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val editor = model.editor
    val detail = recipes.find { it.id == model.selectedId }
    val back: () -> Unit = {
        when {
            model.editor != null -> {
                model.editor = null
                model.selectedPhoto = null
            }
            model.settings -> model.settings = false
            else -> model.selectedId = null
        }
    }
    val nested = editor != null || model.settings || model.selectedId != null
    BackHandler(nested) { if (!model.busy) back() }
    LaunchedEffect(model.message) {
        val notice = model.message ?: return@LaunchedEffect
        snackbar.showSnackbar(notice)
        model.message = null
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Text(when {
                        editor != null -> "Tarif düzenle"
                        model.settings -> "Ayarlar ve yedekleme"
                        model.selectedId != null -> "Tarif"
                        else -> "Yöresel Tarif Defteri"
                    })
                },
                navigationIcon = {
                    if (nested) TextButton(onClick = back, enabled = !model.busy) { Text("Geri") }
                },
                actions = {
                    if (!nested) TextButton(onClick = { model.settings = true }) { Text("Ayarlar") }
                }
            )
        },
        floatingActionButton = {
            if (!nested) ExtendedFloatingActionButton(
                onClick = { model.openEditor(Recipe(region = model.region)) },
                text = { Text("Tarif ekle") },
                icon = { Text("+") }
            )
        }
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                editor != null -> RecipeEditor(editor, model)
                model.settings -> SettingsScreen(model)
                detail != null -> RecipeDetail(detail, model)
                model.selectedId == null -> RecipeList(recipes) { model.selectedId = it }
            }
        }
    }
}

private val turkish = Locale.forLanguageTag("tr-TR")
private fun String.searchKey() = lowercase(turkish).replace('ı', 'i')
private fun Recipe.title() = name.ifBlank { "Adsız tarif" }

@Composable
private fun RecipeList(recipes: List<Recipe>, onSelect: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var region by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("") }
    val visible = recipes.filter {
        (region.isEmpty() || it.region == region) &&
            (category.isEmpty() || it.category == category) &&
            listOf(it.name, it.localName).any { name -> query.trim().searchKey() in name.searchKey() }
    }.sortedWith(compareBy(java.text.Collator.getInstance(turkish)) { it.title() })
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, top = 12.dp, end = 18.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Field(query, { query = it }, "Yemek adı veya yerel ad ara") }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RecipeFilter("Yöre", region, recipes.map { it.region }) { region = it }
                RecipeFilter("Kategori", category, recipes.map { it.category }) { category = it }
            }
        }
        if (visible.isEmpty()) item { Text(if (recipes.isEmpty()) "Henüz tarif yok." else "Aramanıza uygun tarif bulunamadı.") }
        items(visible, key = { it.id }) { recipe ->
            Card(Modifier.fillMaxWidth().clickable { onSelect(recipe.id) }) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(recipe.title(), style = MaterialTheme.typography.titleLarge)
                    if (recipe.localName.isNotBlank()) Text(recipe.localName)
                    val labels = listOf(recipe.region, recipe.category, if (recipe.draft) "Taslak" else "")
                    Text(labels.filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun RecipeFilter(label: String, selected: String, values: List<String>, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) { Text(selected.ifEmpty { label }) }
        DropdownMenu(expanded, { expanded = false }) {
            DropdownMenuItem(text = { Text("Tümü") }, onClick = { onSelect(""); expanded = false })
            values.filter { it.isNotBlank() }.distinct().sorted().forEach { value ->
                DropdownMenuItem(text = { Text(value) }, onClick = { onSelect(value); expanded = false })
            }
        }
    }
}

@Composable
private fun RecipeDetail(recipe: Recipe, model: RecipeViewModel) {
    Page {
        RecipePhoto(recipe, model)
        Text(recipe.title(), style = MaterialTheme.typography.headlineMedium)
        if (recipe.localName.isNotBlank()) Text(recipe.localName, style = MaterialTheme.typography.titleMedium)
        Text(listOf(recipe.region, recipe.category, recipe.portions, if (recipe.draft) "Taslak" else "")
            .filter { it.isNotBlank() }.joinToString(" · "))
        Section("Malzemeler", recipe.ingredients, numbered = false)
        Section("Yapılışı", recipe.steps, numbered = true)
        if (recipe.notes.isNotBlank()) {
            Text("Yöresel notlar", style = MaterialTheme.typography.titleLarge)
            Text(recipe.notes)
        }
        if (recipe.source.isNotBlank()) {
            Text("Kaynak", style = MaterialTheme.typography.titleMedium)
            Text(recipe.source)
        }
        OutlinedButton(onClick = { model.openEditor(recipe) }) { Text("Düzenle") }
    }
}

@Composable
private fun Section(title: String, content: String, numbered: Boolean) {
    if (content.isBlank()) return
    Text(title, style = MaterialTheme.typography.titleLarge)
    content.lineSequence().filter { it.isNotBlank() }.forEachIndexed { index, line ->
        Text(if (numbered) "${index + 1}. $line" else "• $line")
    }
}

@Composable
private fun RecipeEditor(recipe: Recipe, model: RecipeViewModel) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        if (it != null) model.selectedPhoto = it
    }
    Page {
        RecipePhoto(recipe, model, model.selectedPhoto)
        OutlinedButton(
            onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            enabled = !model.busy
        ) { Text(if (recipe.photo.isEmpty() && model.selectedPhoto == null) "Fotoğraf seç" else "Fotoğrafı değiştir") }
        Field(recipe.name, { model.editor = recipe.copy(name = it) }, "Yemek adı", enabled = !model.busy)
        Field(recipe.localName, { model.editor = recipe.copy(localName = it) }, "Yerel adı", enabled = !model.busy)
        Field(recipe.region, { model.editor = recipe.copy(region = it) }, "Yöre (il, ilçe veya köy)", enabled = !model.busy)
        Field(recipe.category, { model.editor = recipe.copy(category = it) }, "Kategori", enabled = !model.busy)
        Field(recipe.portions, { model.editor = recipe.copy(portions = it) }, "Porsiyon", enabled = !model.busy)
        Field(recipe.ingredients, { model.editor = recipe.copy(ingredients = it) },
            "Malzemeler · her satıra bir malzeme", multiline = true, enabled = !model.busy)
        Field(recipe.steps, { model.editor = recipe.copy(steps = it) },
            "Yapılışı · her satıra bir adım", multiline = true, enabled = !model.busy)
        Field(recipe.source, { model.editor = recipe.copy(source = it) }, "Kimden veya nereden öğrenildi?", enabled = !model.busy)
        Field(recipe.notes, { model.editor = recipe.copy(notes = it) }, "Yöresel notlar", multiline = true, enabled = !model.busy)
        Button(onClick = { model.save(false) }, enabled = !model.busy, modifier = Modifier.fillMaxWidth()) { Text("Tarifi kaydet") }
        OutlinedButton(onClick = { model.save(true) }, enabled = !model.busy, modifier = Modifier.fillMaxWidth()) { Text("Taslak olarak kaydet") }
    }
}

@Composable
private fun RecipePhoto(recipe: Recipe, model: RecipeViewModel, selection: Uri? = null) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val bitmap by produceState<android.graphics.Bitmap?>(null, recipe.photo, selection) {
        value = withContext(Dispatchers.IO) {
            try {
                fun stream() = if (selection != null) context.contentResolver.openInputStream(selection)
                    else if (recipe.photo.isNotEmpty()) model.repository.photoFile(recipe.photo).inputStream()
                    else null
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                stream()?.use { BitmapFactory.decodeStream(it, null, options) }
                var sample = 1
                while (maxOf(options.outWidth, options.outHeight) / sample > 1600) sample *= 2
                options.inJustDecodeBounds = false
                options.inSampleSize = sample
                stream()?.use { BitmapFactory.decodeStream(it, null, options) }
            } catch (_: java.io.IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }
    }
    bitmap?.let {
        Image(it.asImageBitmap(), "Tarif fotoğrafı", Modifier.fillMaxWidth().height(220.dp), contentScale = ContentScale.Crop)
    }
}

@Composable
private fun SettingsScreen(model: RecipeViewModel) {
    var defaultRegion by remember { mutableStateOf(model.region) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        if (it != null) model.export(it)
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) model.restore(it)
    }
    Page {
        Text("Yeni tariflerde kullanılacak yöre", style = MaterialTheme.typography.titleLarge)
        Field(defaultRegion, { defaultRegion = it }, "Varsayılan yöre")
        Button(onClick = { model.setDefaultRegion(defaultRegion) }, enabled = !model.busy) { Text("Yöreyi kaydet") }
        Text("Tarif yedeği", style = MaterialTheme.typography.titleLarge)
        Text("ZIP dosyası tarifleri, taslakları ve fotoğrafları içerir.")
        OutlinedButton(onClick = { export.launch("tarif-defteri.zip") }, enabled = !model.busy) { Text("Yedek oluştur") }
        OutlinedButton(onClick = { restore.launch(arrayOf("application/zip", "application/octet-stream")) },
            enabled = !model.busy) { Text("Yedekten tarif ekle") }
        if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content
    )
}

@Composable
private fun Field(value: String, change: (String) -> Unit, label: String, multiline: Boolean = false, enabled: Boolean = true) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), enabled = enabled, label = { Text(label) },
        singleLine = !multiline, minLines = if (multiline) 3 else 1)
}

