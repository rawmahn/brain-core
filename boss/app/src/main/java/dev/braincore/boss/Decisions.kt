package dev.braincore.boss

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

// The Decisions tab: material decisions by the owner, collaborators and agents, as `task.sh decide` records them in
// decisions/index.json on the `decisions` branch of each task repo, newest first.
// Format: Brain Core's boss/README.md, "Decision feed" (and MANUAL.md, "Decision feed").

internal const val DECISIONS_BRANCH = "decisions"

internal data class DecisionEntry(
    /** owner/name of the task repo whose feed holds it. */
    val repo: String, val id: String, val date: String, val decision: String, val why: String = "",
    /** A GitHub login, or `agent:<role>` when an agent decided itself. */
    val by: String = "",
    /** The task it came from: `81`, or `<repo>#81`. */
    val task: String = "",
    val ws: List<String> = emptyList(), val links: List<RunLink> = emptyList(),
    /** id of the earlier decision this one replaces. */
    val supersedes: String = "", val recorded: String = "",
) {
    val byAgent: Boolean get() = by.startsWith("agent:")

    /** "PM agent" for `agent:pm`, "@alex" for a login. */
    fun who(): String = if (byAgent) runGroupLabel(by.removePrefix("agent:").ifBlank { "agent" }) + " agent" else "@$by"

    fun taskNumber(): Int? = Regex("(\\d+)$").find(task)?.groupValues?.get(1)?.toIntOrNull()

    fun json(): JSONObject = JSONObject().put("repo", repo).put("id", id).put("date", date).put("decision", decision)
        .put("why", why).put("by", by).put("task", task).put("ws", JSONArray(ws))
        .put("links", JSONArray(links.map { JSONObject().put("label", it.label).put("url", it.url) }))
        .put("supersedes", supersedes).put("recorded", recorded)
}

internal fun readDecision(o: JSONObject, repo: String) = DecisionEntry(
    repo, o.optString("id"), o.optString("date"), o.optString("decision"), o.optString("why"), o.optString("by"),
    o.opt("task")?.takeIf { it != JSONObject.NULL }?.toString().orEmpty(),
    o.optJSONArray("ws")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty().filter { it.isNotBlank() },
    o.optJSONArray("links")?.objects().orEmpty().map { RunLink(it.optString("label"), it.optString("url")) }
        .filter { it.url.startsWith("https://") },
    o.optString("supersedes"), o.optString("recorded"),
)

/** decisions/index.json of one repo; entries without an id or a decision are skipped. */
internal fun readDecisionIndex(text: String, repo: String): List<DecisionEntry> {
    val root = JSONObject(text)
    require(root.optInt("v") == 1) { "Unsupported decisions data version" }
    return root.optJSONArray("decisions")?.objects().orEmpty().map { readDecision(it, repo) }
        .filter { it.id.isNotBlank() && it.decision.isNotBlank() }
}

/** One feed across repos, newest first (by date, then when it was recorded), as `task.sh decisions` sorts it. */
internal fun mergeDecisions(byRepo: Map<String, List<DecisionEntry>>): List<DecisionEntry> =
    byRepo.values.flatten().sortedWith(compareByDescending<DecisionEntry> { it.date }.thenByDescending { it.recorded })

/** id of a replaced decision -> the decision that replaced it. */
internal fun replacements(feed: List<DecisionEntry>): Map<String, DecisionEntry> =
    feed.filter { it.supersedes.isNotBlank() }.associateBy { it.supersedes }

/** Its workstreams: the `ws` it names, plus, outside home, the task repo it is in (by its repos.yaml name), as for tasks. */
internal fun decisionWorkstreams(d: DecisionEntry, home: String, repos: List<TaskRepo>): List<String> {
    if (d.repo.isBlank() || d.repo.equals(home, ignoreCase = true)) return d.ws
    val own = (repos.firstOrNull { it.fullName.equals(d.repo, ignoreCase = true) }?.name ?: d.repo.substringAfter('/')).lowercase()
    return if (own in d.ws) d.ws else d.ws + own
}

/** The task it came from as a task key ([taskKey]) Boss can open, or null without one. */
internal fun decisionTaskKey(d: DecisionEntry, home: String, repos: List<TaskRepo>): String? {
    val n = d.taskNumber() ?: return null
    val name = d.task.substringBefore('#', "")
    val repo = if (name.isBlank()) d.repo
        else repos.firstOrNull { it.name.equals(name, ignoreCase = true) }?.fullName ?: name.takeIf { '/' in it } ?: d.repo
    return taskKey(if (repo.isBlank() || repo.equals(home, ignoreCase = true)) "" else repo, n)
}

/** Where it belongs: `studio#42` (the task names its repo), `brain #36` for a home task, else the repo's name. */
internal fun decisionWhere(d: DecisionEntry, taskKey: String?): String = when {
    taskKey == null -> d.repo.substringAfter('/')
    '#' in taskKey -> refOf(taskKey)
    else -> listOf(d.repo.substringAfter('/'), refOf(taskKey)).filter { it.isNotBlank() }.joinToString(" ")
}

/** Who decided: everyone, people only, or agents only. */
internal val DECISION_WHO = listOf("all", "people", "agents")

internal fun whoLabel(who: String) = when (who) { "people" -> "People"; "agents" -> "Agents"; else -> "Everyone" }

internal fun filterDecisions(
    feed: List<DecisionEntry>, filter: Set<String>, who: String, home: String, repos: List<TaskRepo>,
): List<DecisionEntry> = feed.filter { d ->
    (who != "people" || !d.byAgent) && (who != "agents" || d.byAgent) &&
        matchesFilter(decisionWorkstreams(d, home, repos), filter)
}

internal fun decisionDate(date: String): String = runCatching {
    LocalDate.parse(date).format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH))
}.getOrDefault(date)

internal fun decisionsJson(feed: List<DecisionEntry>): String = JSONArray(feed.map { it.json() }).toString()
internal fun decisionsFromJson(text: String): List<DecisionEntry> =
    JSONArray(text).objects().map { readDecision(it, it.optString("repo")) }

@Composable
internal fun DecisionsScreen(onOpenTask: (String) -> Unit, onSettings: () -> Unit) {
    val ctx = LocalContext.current
    val uri = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var feed by remember { mutableStateOf(Store.decisions(ctx)) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(Store.decisionsFilter(ctx)) }
    var who by remember { mutableStateOf(Store.decisionsWho(ctx)) }
    val home = Store.repo(ctx)
    val repos = remember(feed) { Store.taskRepos(ctx) }
    fun refresh() = scope.launch {
        if (loading) return@launch
        loading = true; error = ""
        try {
            val (fresh, warning) = Store.syncDecisions(ctx)
            feed = fresh; error = warning
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { error = Store.describe(e)
        } finally { loading = false }
    }
    LaunchedEffect(Unit) { refresh() }
    DecisionsContent(feed, loading, error, { refresh() }, onSettings, onOpenTask, { uri.openUri(it) }, home, repos,
        filter, { filter = it; Store.setDecisionsFilter(ctx, it) }, who, { who = it; Store.setDecisionsWho(ctx, it) })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DecisionsContent(
    feed: List<DecisionEntry>, loading: Boolean, error: String, onRefresh: () -> Unit, onSettings: () -> Unit,
    onOpenTask: (String) -> Unit, onOpen: (String) -> Unit, homeRepo: String = "", repos: List<TaskRepo> = emptyList(),
    filter: Set<String> = emptySet(), onFilter: (Set<String>) -> Unit = {}, who: String = "all", onWho: (String) -> Unit = {},
) {
    val replaced = remember(feed) { replacements(feed) }
    val workstreams = remember(feed, filter) {
        (feed.flatMap { decisionWorkstreams(it, homeRepo, repos) } + filter.map { it.removePrefix("-") }).distinct().sorted()
    }
    val shown = filterDecisions(feed, filter, who, homeRepo, repos)
    Scaffold(topBar = { OverviewBar("Decisions", loading, onRefresh, onSettings, AiReference.screen("Decisions", homeRepo)) }) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text("What was decided", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text("Material decisions by people and agents, newest first. Tap one to open its task.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    WorkstreamFilter(workstreams, filter, onChange = onFilter)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DECISION_WHO.forEach { w -> FilterChip(selected = w == who, onClick = { onWho(w) }, label = { Text(whoLabel(w)) }) }
                    }
                }
            }
            if (error.isNotBlank()) item { ErrorBanner(error) }
            if (feed.isEmpty() && !loading) item {
                Panel { Text("No decisions recorded yet. Agents and people add one with task.sh decide (boss/README.md, \"Decision feed\").",
                    Modifier.padding(20.dp)) }
            } else if (shown.isEmpty() && !loading) item { Panel { Text("No decisions match this filter.", Modifier.padding(20.dp)) } }
            items(shown, key = { it.repo + ":" + it.id }) { d ->
                val taskKey = decisionTaskKey(d, homeRepo, repos)
                val newer = replaced[d.id]
                val dim = MaterialTheme.colorScheme.onSurfaceVariant
                Panel(onClick = taskKey?.let { k -> { onOpenTask(k) } }) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(decisionDate(d.date), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            if (d.byAgent) Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = MaterialTheme.shapes.small) {
                                Text(d.who(), Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer)
                            } else Text(d.who(), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            Text(decisionWhere(d, taskKey),
                                style = MaterialTheme.typography.labelMedium, color = dim)
                        }
                        Text(d.decision, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                            color = if (newer != null) dim else MaterialTheme.colorScheme.onSurface,
                            textDecoration = if (newer != null) TextDecoration.LineThrough else null)
                        if (newer != null) Text("Replaced on ${decisionDate(newer.date)}: ${newer.decision}",
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
                        if (d.why.isNotBlank()) Text(d.why, style = MaterialTheme.typography.bodyMedium)
                        if (d.ws.isNotEmpty()) Text(d.ws.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = dim)
                        if (d.links.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            d.links.take(6).forEach { l -> TextButton(onClick = { onOpen(l.url) }) { Text(l.label) } }
                        }
                    }
                }
            }
        }
    }
}
