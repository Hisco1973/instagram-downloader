package com.socialgrab.app.ui.categories

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.socialgrab.app.SocialGrabApp
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * v1.1.18: sezione Categorie di Ale. Ogni categoria e' una "cartella" che
 * puo' contenere piu' download, e un download puo' stare in piu' categorie
 * (tag). Da qui: crea categoria, apre la categoria (va in Cronologia col
 * filtro attivo), cancella categoria.
 */
class CategoriesViewModel : ViewModel() {

    private val repo = SocialGrabApp.get().repository

    /** (nome categoria, quanti contenuti ce l'hanno) + totale senza categoria */
    data class CategoryRow(val name: String, val count: Int)

    val rows: StateFlow<List<CategoryRow>> =
        combine(repo.observeCategories(), repo.observeAll()) { cats, contents ->
            val list = cats.map { c ->
                CategoryRow(c.name, contents.count { it.categories.contains(c.name) })
            }.sortedBy { it.name.lowercase() }
            val noCat = contents.count { it.categories.isEmpty() }
            if (noCat > 0) list + CategoryRow("(senza categoria)", noCat) else list
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun createCategory(name: String, onDone: (String) -> Unit) {
        val clean = name.trim()
        if (clean.isEmpty()) {
            onDone("Nome vuoto")
            return
        }
        viewModelScope.launch {
            repo.createCategory(clean)
            onDone("Categoria \"$clean\" creata")
        }
    }

    fun deleteCategory(name: String, onDone: (String) -> Unit) {
        viewModelScope.launch {
            if (name == "(senza categoria)") {
                onDone("Questa non si cancella: e' solo un filtro")
                return@launch
            }
            repo.deleteCategoryEverywhere(name)
            onDone("Categoria \"$name\" cancellata (i file restano)")
        }
    }
}

@Composable
fun CategoriesScreen(onOpenCategory: (String?) -> Unit) {
    val viewModel: CategoriesViewModel = viewModel { CategoriesViewModel() }
    val rows by viewModel.rows.collectAsState()
    var showCreate by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<String?>(null) }
    var toast by remember { mutableStateOf("") }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        floatingActionButton = {
            FloatingActionButton(onClick = { showCreate = true }) {
                Icon(Icons.Filled.Add, "Nuova categoria")
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Categorie",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }
            if (toast.isNotBlank()) {
                Text(
                    toast,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(Modifier.height(8.dp))

            if (rows.isEmpty()) {
                Text(
                    "Nessuna categoria. Tocca il + per crearne una (es. \"Sfondi 4K\"), " +
                        "poi assegnala ai post dal loro dettaglio in Cronologia.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(rows, key = { it.name }) { row ->
                        val isNoCat = row.name == "(senza categoria)"
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onOpenCategory(if (isNoCat) "" else row.name)
                                },
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surface
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Filled.Folder, null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                                Column(
                                    Modifier
                                        .weight(1f)
                                        .padding(start = 12.dp)
                                ) {
                                    Text(
                                        row.name,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        if (row.count == 1) "1 contenuto" else "${row.count} contenuti",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (!isNoCat) {
                                    IconButton(onClick = { confirmDelete = row.name }) {
                                        Icon(
                                            Icons.Filled.Delete, "Cancella categoria",
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    item { Spacer(Modifier.height(80.dp)) }
                }
            }
        }
    }

    if (showCreate) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreate = false },
            title = { Text("Nuova categoria") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("es. Sfondi 4K") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.createCategory(name) { msg ->
                        toast = msg
                    }
                    showCreate = false
                }) { Text("Crea") }
            },
            dismissButton = {
                TextButton(onClick = { showCreate = false }) { Text("Annulla") }
            }
        )
    }

    confirmDelete?.let { name ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Cancellare la categoria \"$name\"?") },
            text = {
                Text(
                    "La categoria viene tolta da tutti i post. I file e i post NON vengono cancellati."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteCategory(name) { msg -> toast = msg }
                    confirmDelete = null
                }) { Text("Cancella categoria", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text("Annulla") }
            }
        )
    }
}
