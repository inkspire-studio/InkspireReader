package com.inkspire.ebookreader.ui.bookcontent.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.inkspire.ebookreader.domain.model.Book
import com.inkspire.ebookreader.tts.vieneu.VieNeuModel
import com.inkspire.ebookreader.tts.vieneu.VieNeuSpeaker
import com.inkspire.ebookreader.tts.vieneu.turbo.VieNeuTurboVoice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.text.BreakIterator
import java.util.Locale
import java.util.UUID

class TTSManager(
    private val context: Context
) {
    private val _isReady = MutableStateFlow(false)

    /**
     * Whether the current engine has finished starting. Voices, languages, speed and pitch can only be read or set once it
     * has, and they belong to the engine: after [switchEngine] they have to be set again when this turns true.
     */
    val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    /** The engine asked for last, as stored in the preferences: empty means the system's default engine. */
    private var requestedEngine: String = ""
    private var tts: TextToSpeech = createEngine(requestedEngine)

    private val _events = MutableSharedFlow<TTSEvent>(
        extraBufferCapacity = 64
    )
    val events: SharedFlow<TTSEvent> = _events.asSharedFlow()
    private lateinit var bookInfo: Book
    private var chapterContent: List<String> = emptyList()

    private var paragraphOffset: Int = 0
    private var lastWordStartInSegment: Int = 0
    private var isActivated: Boolean = false

    private data class ChunkMetadata(
        val textToSpeak: String,
        val audioStartOffset: Int,
        val sentenceStart: Int,
        val sentenceEnd: Int
    )

    private val currentChunks = mutableListOf<ChunkMetadata>()

    private var currentHighlightedSentenceStart: Int = -1

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            updateHighlightAndResume(utteranceId, 0)
        }

        override fun onDone(utteranceId: String?) {
            if (utteranceId?.startsWith("para_") == true) {
                val parts = utteranceId.split("_")
                if (parts.size >= 6) {
                    val chunkIndex = parts[3].toInt()
                    val totalChunks = parts[5].toInt()

                    if (chunkIndex == totalChunks - 1) {
                        paragraphOffset = 0
                        lastWordStartInSegment = 0
                        checkPLayNextParagraph()
                    }
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {}

        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
            super.onRangeStart(utteranceId, start, end, frame)
            updateHighlightAndResume(utteranceId, start)
        }
    }

    /**
     * Starts [enginePackage], or the system's default engine when it is empty. Android falls back to the default by itself
     * when the package is not installed. A callback from an engine that has since been replaced is ignored.
     */
    private fun createEngine(enginePackage: String): TextToSpeech {
        lateinit var engine: TextToSpeech
        engine = TextToSpeech(context, { status -> onEngineInit(engine, status) }, enginePackage.ifEmpty { null })
        return engine
    }

    private fun onEngineInit(engine: TextToSpeech, status: Int) {
        if (engine !== tts || status != TextToSpeech.SUCCESS) return
        engine.language = Locale.getDefault().stripExtensions()
        engine.setOnUtteranceProgressListener(progressListener)
        _isReady.value = true
    }

    /**
     * Replaces the speech engine with [enginePackage]: an Android engine's package, empty for the system default, or
     * [VIENEU_ENGINE], which falls back to the system default while its files are not downloaded. Reading in progress is
     * paused rather than stopped, so it resumes from the same place once the user presses play.
     *
     * Returns true when [isReady] has dropped and will rise once the new Android engine has started; speed, pitch and voice
     * have to wait for that. VieNeu needs no wait, and Android's engine stays loaded under it for the settings screen.
     */
    fun switchEngine(enginePackage: String): Boolean {
        val wanted = if (enginePackage == VIENEU_ENGINE && !isVieNeuInstalled()) "" else enginePackage
        if (wanted == requestedEngine) return false
        val leavingVieNeu = usesVieNeu
        requestedEngine = wanted
        if (isActivated) checkPause()
        if (wanted == VIENEU_ENGINE) {
            tts.stop()
            return false
        }
        if (leavingVieNeu) {
            vieNeu?.release()
            vieNeu = null
        }
        _isReady.value = false
        val old = tts
        tts = createEngine(wanted)
        old.setOnUtteranceProgressListener(null)
        old.stop()
        old.shutdown()
        return true
    }

    /** Whether reading goes through VieNeu rather than an Android engine. */
    val usesVieNeu: Boolean get() = requestedEngine == VIENEU_ENGINE

    /** Whether VieNeu can be used here: an arm64 phone with its files downloaded. */
    fun isVieNeuInstalled(): Boolean = VieNeuModel.isSupported && VieNeuModel.isInstalled(context)

    private var vieNeu: VieNeuSpeaker? = null
    private var speechRate = 1f

    private fun vieNeuSpeaker(): VieNeuSpeaker = vieNeu ?: VieNeuSpeaker(context, object : VieNeuSpeaker.Listener {
        override fun onChunkStart(paragraph: Int, start: Int, end: Int) {
            lastWordStartInSegment = start
            _events.tryEmit(TTSEvent.OnReadOffset(start))
            _events.tryEmit(TTSEvent.OnRangeStart(start, end))
        }

        override fun onParagraphDone(paragraph: Int) {
            paragraphOffset = 0
            lastWordStartInSegment = 0
            checkPLayNextParagraph()
        }

        override fun onError(error: Throwable) {
            _events.tryEmit(TTSEvent.StopReading)
        }
    }).also {
        it.speed = speechRate
        vieNeu = it
    }

    /** VieNeu's preset voices, the default first. */
    fun vieNeuVoices(): List<VieNeuTurboVoice> = vieNeuSpeaker().voices

    /** Uses the VieNeu voice called [name], or the default voice when there is none by that name. */
    fun updateVieNeuVoice(name: String): VieNeuTurboVoice {
        val speaker = vieNeuSpeaker()
        return (speaker.voices.find { it.name == name } ?: speaker.voices.first()).also { speaker.voice = it }
    }

    /** Says [text] with the current engine and voice, outside of any book. */
    fun testVoice(text: String) {
        if (usesVieNeu) vieNeuSpeaker().speak(listOf(text), 0) else tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "test")
    }

    /**
     * The speech engines this app may use, as Android lists them. Samsung firmware marks its own engine private, so on a
     * Samsung phone it is left out and Google's is often the only one.
     */
    fun installedEngines(): List<TextToSpeech.EngineInfo> = tts.engines

    /** Package name of the engine the system is set to use. */
    fun systemDefaultEngine(): String = tts.defaultEngine

    private fun updateHighlightAndResume(utteranceId: String?, wordStartInUtterance: Int) {
        if (utteranceId != null && utteranceId.startsWith("para_")) {
            try {
                val parts = utteranceId.split("_")
                val chunkIndex = parts[3].toInt()
                val metadata = currentChunks.getOrNull(chunkIndex) ?: return

                val absoluteWordOffset = metadata.audioStartOffset + wordStartInUtterance

                lastWordStartInSegment = absoluteWordOffset

                _events.tryEmit(TTSEvent.OnReadOffset(absoluteWordOffset))

                if (currentHighlightedSentenceStart != metadata.sentenceStart) {
                    currentHighlightedSentenceStart = metadata.sentenceStart
                    _events.tryEmit(TTSEvent.OnRangeStart(metadata.sentenceStart, metadata.sentenceEnd))
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun checkPlayNextChapter() {
        _events.tryEmit(TTSEvent.OnRangeStart(0, 0))
        _events.tryEmit(TTSEvent.CheckPlayNextChapter)
    }

    fun checkPlayPreviousChapter() {
        _events.tryEmit(TTSEvent.OnRangeStart(0, 0))
        _events.tryEmit(TTSEvent.CheckPlayPreviousChapter)
    }

    fun checkPLayNextParagraph() {
        _events.tryEmit(TTSEvent.OnRangeStart(0, 0))
        _events.tryEmit(TTSEvent.CheckPlayNextParagraph)
    }

    fun checkPause() {
        _events.tryEmit(TTSEvent.CheckPauseReading)
    }

    fun checkResume() {
        _events.tryEmit(TTSEvent.CheckResumeReading)
    }

    fun startReading(paragraphIndex: Int) {
        if (chapterContent.isNotEmpty() && paragraphIndex in chapterContent.indices) {
            paragraphOffset = 0
            lastWordStartInSegment = 0

            val text = chapterContent[paragraphIndex]
            speakInternal(text, paragraphIndex)
        } else {
            checkPlayNextChapter()
        }
    }

    fun stopReading(isFromService: Boolean = false) {
        tts.stop()
        vieNeu?.stop()
        paragraphOffset = 0
        lastWordStartInSegment = 0
        if (isFromService) {
            _events.tryEmit(TTSEvent.StopReading)
        }
    }

    fun pauseReading() {
        paragraphOffset = lastWordStartInSegment
        tts.stop()
        vieNeu?.stop()
    }

    fun resumeReading(paragraphIndex: Int) {
        if (chapterContent.isEmpty() || paragraphIndex !in chapterContent.indices) return

        val fullText = chapterContent[paragraphIndex]
        val resumeIndex = paragraphOffset.coerceIn(0, fullText.length)

        if (resumeIndex >= fullText.length && fullText.isNotEmpty()) {
            checkPLayNextParagraph()
            return
        }

        speakInternal(fullText, paragraphIndex, baseOffset = resumeIndex)
    }

    private fun speakInternal(text: String, paragraphIndex: Int, baseOffset: Int = 0) {
        if (usesVieNeu) {
            vieNeuSpeaker().speak(chapterContent, paragraphIndex, baseOffset)
            return
        }
        currentChunks.clear()
        currentHighlightedSentenceStart = -1

        val targetLocale = tts.voice?.locale ?: Locale.getDefault().stripExtensions()
        val iterator = BreakIterator.getSentenceInstance(targetLocale)
        iterator.setText(text)

        var start = iterator.first()
        var end = iterator.next()

        while (end != BreakIterator.DONE) {
            if (end > baseOffset) {
                val audioStart = if (start < baseOffset) baseOffset else start

                val textToSpeak = text.substring(audioStart, end)

                if (textToSpeak.isNotBlank()) {
                    currentChunks.add(
                        ChunkMetadata(
                            textToSpeak = textToSpeak,
                            audioStartOffset = audioStart,
                            sentenceStart = start,
                            sentenceEnd = end
                        )
                    )
                }
            }
            start = end
            end = iterator.next()
        }

        if (currentChunks.isEmpty()) {
            checkPLayNextParagraph()
            return
        }

        val uniqueId = UUID.randomUUID().toString()
        val totalChunks = currentChunks.size

        currentChunks.forEachIndexed { index, metadata ->
            val utteranceId = "para_${paragraphIndex}_sent_${index}_of_${totalChunks}_$uniqueId"

            tts.speak(
                metadata.textToSpeak,
                if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                null,
                utteranceId
            )
        }
    }

    suspend fun getAvailableVoicesAndLanguages() = withContext(Dispatchers.IO) {
        val languages = tts.availableLanguages?.toList()?.sortedBy { it.displayName } ?: emptyList()
        val voices = tts.voices?.sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.name })) ?: emptyList()
        languages to voices
    }

    fun updateTTSActivated(isActivated: Boolean) { this.isActivated = isActivated }
    fun updateLanguage(locale: Locale) { tts.language = locale }
    fun updateSpeed(rate: Float) {
        speechRate = rate
        tts.setSpeechRate(rate)
        vieNeu?.speed = rate
    }
    fun updatePitch(pitch: Float) { tts.setPitch(pitch) }
    fun updateVoice(voice: Voice) { tts.voice = voice }
    fun updateChapter(chapter: List<String>) { chapterContent = chapter }

    /**
     * Replaces the text of the chapter being read, after an edit or a newly hidden text changed it. Paragraphs not yet reached
     * are read from the new text when they come. When the paragraph at [paragraphIndex] itself changed, the place reached in it
     * means nothing in the new text, so it is read again from its start: at once if [isSpeaking], otherwise on resume.
     */
    fun replaceChapter(chapter: List<String>, paragraphIndex: Int, isSpeaking: Boolean) {
        val paragraphChanged = chapterContent.getOrNull(paragraphIndex) != chapter.getOrNull(paragraphIndex)
        chapterContent = chapter
        if (!paragraphChanged) return
        paragraphOffset = 0
        lastWordStartInSegment = 0
        if (isSpeaking) startReading(paragraphIndex)
    }
    fun updateBookInfo(bookInfo: Book) { this.bookInfo = bookInfo }
    fun getTTS(): TextToSpeech { return tts }
    fun getIsTTSActivated(): Boolean = this.isActivated

    companion object {
        /** The engine preference value for VieNeu, which is not an Android engine and has no package. */
        const val VIENEU_ENGINE = "vieneu"
    }
}