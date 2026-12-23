package com.example.movix

import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.leanback.app.BackgroundManager
import androidx.leanback.app.BrowseSupportFragment
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.ListRowPresenter
import androidx.leanback.widget.OnItemViewClickedListener
import androidx.leanback.widget.OnItemViewSelectedListener
import androidx.leanback.widget.Presenter
import androidx.leanback.widget.Row
import androidx.leanback.widget.RowPresenter
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import com.example.movix.config.AppMode
import com.example.movix.config.AppModeStore
import com.example.movix.data.Repository
import com.example.movix.history.WatchHistory
import kotlinx.coroutines.launch
import java.util.Timer
import java.util.TimerTask

class MainFragment : BrowseSupportFragment() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var backgroundManager: BackgroundManager
    private var defaultBackground: Drawable? = null
    private lateinit var metrics: DisplayMetrics
    private var backgroundTimer: Timer? = null
    private var backgroundUri: String? = null

    private lateinit var rowsAdapter: ArrayObjectAdapter

    // ── État du défilement infini "Je ne sais pas quoi regarder" ─────────────
    private var suggestionAdapter: ArrayObjectAdapter? = null
    private var resumeAdapter: ArrayObjectAdapter? = null
    private var suggestionPage = 0
    private var loadingMore = false
    private val suggestionSeen = mutableSetOf<Long>()

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)
        prepareBackgroundManager()
        setupUIElements()
        setupAdapter()
        setupEventListeners()
        loadRows()
        showLastCrashIfAny()
    }

    override fun onDestroy() {
        super.onDestroy()
        backgroundTimer?.cancel()
    }

    private fun prepareBackgroundManager() {
        backgroundManager = BackgroundManager.getInstance(activity)
        backgroundManager.attach(requireActivity().window)
        defaultBackground = ContextCompat.getDrawable(requireActivity(), R.drawable.default_background)
        metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        requireActivity().windowManager.defaultDisplay.getMetrics(metrics)
    }

    private fun setupUIElements() {
        refreshTitle()
        headersState = HEADERS_ENABLED
        isHeadersTransitionOnBackEnabled = true
        brandColor = ContextCompat.getColor(requireActivity(), R.color.fastlane_background)
        searchAffordanceColor = ContextCompat.getColor(requireActivity(), R.color.search_opaque)
    }

    private fun refreshTitle() {
        val mode = AppModeStore.current(requireContext().applicationContext)
        val modeLabel = AppModeStore.label(mode)
        title = "${getString(R.string.browse_title)}  •  $modeLabel  •  v${BuildConfig.VERSION_NAME}"
    }

    private fun setupAdapter() {
        rowsAdapter = ArrayObjectAdapter(ListRowPresenter())
        adapter = rowsAdapter
    }

    private fun loadRows() {
        val mode = AppModeStore.current(requireContext().applicationContext)
        refreshTitle()
        lifecycleScope.launch {
            val rows = runCatching { Repository.rows(mode) }.getOrDefault(emptyList())
            val cardPresenter = CardPresenter()
            rowsAdapter.clear()

            // Réinitialise l'état du défilement infini à chaque (re)chargement
            suggestionPage = 0
            loadingMore = false
            suggestionSeen.clear()
            suggestionAdapter = null

            // ── Rangée "Mode" en tout premier — bascule Films/Séries <-> Animé
            var rowIndex = 0L
            val modeAdapter = ArrayObjectAdapter(ModeItemPresenter())
            modeAdapter.add(ModeItem(AppMode.FILMS_SERIES, mode == AppMode.FILMS_SERIES))
            modeAdapter.add(ModeItem(AppMode.ANIME, mode == AppMode.ANIME))
            modeAdapter.add(LiveTvEntry)
            rowsAdapter.add(ListRow(HeaderItem(rowIndex++, "Mode"), modeAdapter))

            // ── Reprendre (historique) ──────────────────────────────────────
            resumeAdapter = null
            refreshResumeRow()

            // ── Suggestions à défilement infini ─────────────────────────────
            val suggAdapter = ArrayObjectAdapter(cardPresenter)
            suggestionAdapter = suggAdapter
            rowsAdapter.add(ListRow(
                HeaderItem(rowIndex++, "Je ne sais pas quoi regarder — défilez pour plus"),
                suggAdapter
            ))
            loadMoreSuggestions()

            rows.forEach { (title, items) ->
                val rowAdapter = ArrayObjectAdapter(cardPresenter)
                items.forEach { rowAdapter.add(Movie.fromTmdb(it)) }
                val header = HeaderItem(rowIndex++, title)
                rowsAdapter.add(ListRow(header, rowAdapter))
            }

            // Row "À propos" en fin de liste — la version apparaît dans le drawer gauche
            val infoHeader = HeaderItem(
                rowIndex,
                "Movix TV  •  v${BuildConfig.VERSION_NAME}"
            )
            val infoAdapter = ArrayObjectAdapter(InfoItemPresenter())
            infoAdapter.add("Version installée : ${BuildConfig.VERSION_NAME}")
            infoAdapter.add("Vérifier les mises à jour")
            infoAdapter.add("Serveur Movix : ${com.example.movix.config.MovixConfig.currentApiHost(requireContext())}")
            infoAdapter.add("Voir le dernier crash")
            rowsAdapter.add(ListRow(infoHeader, infoAdapter))

            if (rows.isEmpty()) {
                Toast.makeText(
                    requireContext(),
                    "Impossible de charger le catalogue. Vérifie la connexion.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // L'épisode et la minute ont pu changer pendant la lecture
        refreshResumeRow()
    }

    /** Crée ou met à jour la rangée « Reprendre », juste sous la rangée « Mode ». */
    private fun refreshResumeRow() {
        if (!::rowsAdapter.isInitialized || rowsAdapter.size() == 0) return // catalogue pas encore chargé
        val movies = WatchHistory.all(requireContext().applicationContext).map { entry ->
            Movie(
                id = entry.tmdbId,
                tmdbId = entry.tmdbId,
                isTv = entry.isTv,
                title = entry.title,
                cardImageUrl = entry.posterUrl,
                backgroundImageUrl = entry.backdropUrl,
                year = entry.resumeLabel
            )
        }
        val current = resumeAdapter
        if (current == null) {
            if (movies.isEmpty()) return
            val created = ArrayObjectAdapter(CardPresenter()).apply { addAll(0, movies) }
            resumeAdapter = created
            rowsAdapter.add(1, ListRow(HeaderItem(RESUME_ROW_ID, "Reprendre"), created))
        } else if (current.unmodifiableList<Movie>() != movies) {
            current.setItems(movies, null)
        }
    }

    private fun showLastCrashIfAny() {
        val crash = MovixApp.consumeLastCrash(requireContext().applicationContext) ?: return
        val preview = crash.lines().take(20).joinToString("\n")
        AlertDialog.Builder(requireContext(), R.style.MovixDialog)
            .setTitle("Plantage précédent détecté")
            .setMessage(preview)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun setupEventListeners() {
        setOnSearchClickedListener {
            startActivity(Intent(requireActivity(), SearchActivity::class.java))
        }
        onItemViewClickedListener = ItemViewClickedListener()
        onItemViewSelectedListener = ItemViewSelectedListener()
    }

    private inner class ItemViewClickedListener : OnItemViewClickedListener {
        override fun onItemClicked(
            itemViewHolder: Presenter.ViewHolder,
            item: Any,
            rowViewHolder: RowPresenter.ViewHolder,
            row: Row
        ) {
            try {
                when (item) {
                    is Movie -> openDetails(item)
                    is ModeItem -> handleModeClick(item)
                    is LiveTvEntry -> startActivity(Intent(requireActivity(), LiveTvActivity::class.java))
                    is String -> handleInfoAction(item)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Click failed", t)
                Toast.makeText(
                    requireContext(),
                    "Erreur: ${t.javaClass.simpleName} — ${t.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun handleModeClick(item: ModeItem) {
        val ctx = requireContext().applicationContext
        val current = AppModeStore.current(ctx)
        if (item.mode == current) {
            Toast.makeText(requireContext(), "Mode déjà actif : ${AppModeStore.label(current)}", Toast.LENGTH_SHORT).show()
            return
        }
        AppModeStore.set(ctx, item.mode)
        Toast.makeText(requireContext(), "Mode : ${AppModeStore.label(item.mode)} — rechargement…", Toast.LENGTH_SHORT).show()
        loadRows()
    }

    private fun openDetails(movie: Movie) {
        val intent = Intent(requireActivity(), DetailsActivity::class.java)
        intent.putExtra(DetailsActivity.MOVIE, movie)
        startActivity(intent)
    }

    private fun handleInfoAction(item: String) {
        when {
            item.startsWith("Vérifier") -> {
                Toast.makeText(requireContext(), "Recherche d'une mise à jour…", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    com.example.movix.update.UpdateManager.checkAndPrompt(requireActivity())
                }
            }
            item.startsWith("Serveur") -> {
                com.example.movix.config.SettingsDialog.show(requireContext(), lifecycleScope)
            }
            item.startsWith("Voir") -> {
                val crash = MovixApp.consumeLastCrash(requireContext().applicationContext)
                AlertDialog.Builder(requireContext(), R.style.MovixDialog)
                    .setTitle("Dernier crash")
                    .setMessage(crash?.lines()?.take(30)?.joinToString("\n") ?: "Aucun crash enregistré.")
                    .setPositiveButton("OK", null)
                    .show()
            }
            else -> Toast.makeText(requireContext(), item, Toast.LENGTH_SHORT).show()
        }
    }

    private inner class ItemViewSelectedListener : OnItemViewSelectedListener {
        override fun onItemSelected(
            itemViewHolder: Presenter.ViewHolder?, item: Any?,
            rowViewHolder: RowPresenter.ViewHolder, row: Row
        ) {
            if (item is Movie) {
                backgroundUri = item.backgroundImageUrl
                startBackgroundTimer()
                maybeLoadMoreSuggestions(item, row)
            }
        }
    }

    /**
     * Quand l'item sélectionné approche la fin de la rangée "suggestions",
     * charge la page suivante et l'ajoute à la suite (défilement infini).
     */
    private fun maybeLoadMoreSuggestions(item: Movie, row: Row?) {
        val adapter = suggestionAdapter ?: return
        if (row !is ListRow || row.adapter !== adapter) return
        val idx = adapter.indexOf(item)
        if (idx >= 0 && idx >= adapter.size() - PREFETCH_THRESHOLD) {
            loadMoreSuggestions()
        }
    }

    private fun loadMoreSuggestions() {
        if (loadingMore) return
        val adapter = suggestionAdapter ?: return
        loadingMore = true
        val mode = AppModeStore.current(requireContext().applicationContext)
        val nextPage = suggestionPage + 1
        lifecycleScope.launch {
            val items = runCatching { Repository.suggestionPage(mode, nextPage) }.getOrDefault(emptyList())
            // Ignore si le mode a changé entre-temps (adapter remplacé)
            if (suggestionAdapter === adapter) {
                items.filter { suggestionSeen.add(it.id) }
                    .forEach { adapter.add(Movie.fromTmdb(it)) }
                if (items.isNotEmpty()) suggestionPage = nextPage
            }
            loadingMore = false
        }
    }

    private fun updateBackground(uri: String?) {
        if (uri.isNullOrBlank()) return
        if (!isAdded) return
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        Glide.with(this)
            .load(uri)
            .centerCrop()
            .error(defaultBackground)
            .into(object : CustomTarget<Drawable>(width, height) {
                override fun onResourceReady(resource: Drawable, transition: Transition<in Drawable>?) {
                    backgroundManager.drawable = resource
                }
                override fun onLoadCleared(placeholder: Drawable?) {}
            })
        backgroundTimer?.cancel()
    }

    private fun startBackgroundTimer() {
        backgroundTimer?.cancel()
        backgroundTimer = Timer()
        backgroundTimer?.schedule(object : TimerTask() {
            override fun run() {
                mainHandler.post { updateBackground(backgroundUri) }
            }
        }, BACKGROUND_UPDATE_DELAY.toLong())
    }

    private inner class InfoItemPresenter : Presenter() {
        override fun onCreateViewHolder(parent: ViewGroup): ViewHolder {
            val view = TextView(parent.context)
            view.layoutParams = ViewGroup.LayoutParams(INFO_W, INFO_H)
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            view.gravity = Gravity.CENTER
            view.setPadding(24, 24, 24, 24)
            view.setBackgroundColor(ContextCompat.getColor(parent.context, R.color.default_background))
            view.setTextColor(0xFFFFFFFF.toInt())
            return ViewHolder(view)
        }
        override fun onBindViewHolder(viewHolder: ViewHolder, item: Any?) {
            (viewHolder.view as TextView).text = item as String
        }
        override fun onUnbindViewHolder(viewHolder: ViewHolder) {}
    }

    /** Item d'une rangée bascule de mode (Films & Séries / Animé). */
    private data class ModeItem(val mode: AppMode, val isActive: Boolean)

    /** Raccourci vers l'écran TV en direct, dans la rangée Mode. */
    private object LiveTvEntry

    private inner class ModeItemPresenter : Presenter() {
        override fun onCreateViewHolder(parent: ViewGroup): ViewHolder {
            val view = TextView(parent.context)
            view.layoutParams = ViewGroup.LayoutParams(MODE_W, MODE_H)
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            view.gravity = Gravity.CENTER
            view.setPadding(24, 24, 24, 24)
            view.setTextColor(0xFFFFFFFF.toInt())
            view.textSize = 18f
            return ViewHolder(view)
        }
        override fun onBindViewHolder(viewHolder: ViewHolder, item: Any?) {
            val tv = viewHolder.view as TextView
            if (item is LiveTvEntry) {
                tv.text = "📺 TV en direct"
                tv.setBackgroundColor(0xFFC62828.toInt())
                return
            }
            val mi = item as ModeItem
            val prefix = if (mi.isActive) "▶ " else ""
            tv.text = "$prefix${AppModeStore.label(mi.mode)}"
            val bgColor = if (mi.isActive) 0xFF4CAF50.toInt() else 0xFF222222.toInt()
            tv.setBackgroundColor(bgColor)
        }
        override fun onUnbindViewHolder(viewHolder: ViewHolder) {}
    }

    companion object {
        private const val TAG = "MainFragment"
        private const val RESUME_ROW_ID = 10_000L
        private const val BACKGROUND_UPDATE_DELAY = 300
        // Précharge la page suivante quand il reste ≤ N cartes avant la fin
        private const val PREFETCH_THRESHOLD = 6
        private const val INFO_W = 380
        private const val INFO_H = 140
        private const val MODE_W = 380
        private const val MODE_H = 140
    }
}
