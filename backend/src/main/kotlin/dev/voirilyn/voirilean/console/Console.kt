package dev.voirilyn.voirilean.console

import dev.voirilyn.voirilean.console.AnsiStyle.Companion.RESET
import dev.voirilyn.voirilean.console.Console.historyFile
import dev.voirilyn.voirilean.console.command.CommandSender
import dev.voirilyn.voirilean.console.command.LineParser
import dev.voirilyn.voirilean.console.command.ParsedLine
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.logger.VoirileanLogger.nativeOut
import dev.voirilyn.voirilean.utils.Power.shutdown
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jline.reader.EndOfFileException
import org.jline.reader.LineReader
import org.jline.reader.LineReaderBuilder
import org.jline.reader.UserInterruptException
import org.jline.reader.impl.LineReaderImpl
import org.jline.terminal.Terminal
import org.jline.terminal.TerminalBuilder
import org.jline.widget.AutopairWidgets
import org.jline.widget.AutosuggestionWidgets
import sun.misc.Signal
import java.io.File

object Console {
    private val logger = VoirileanLogger.getLogger<Console>()
    private val terminal: Terminal?

    var ansiColorMode: ColorDisplayMode = ColorDisplayMode.RGB
    var ansiEffectMode: EffectDisplayMode = EffectDisplayMode.ON

    val lineReader: LineReaderImpl?

    init {
        var term: Terminal? = null
        var reader: LineReaderImpl? = null
        try {
            term = TerminalBuilder.builder().jansi(true).build()
            if (term.type == "dumb") {
                term.close()
                term = null
            } else {
                runCatching {
                    Signal.handle(Signal("INT")) { onUserInterrupt(ConsoleCommandSender) }
                    Signal.handle(Signal("TSTP")) { onUserInterrupt(ConsoleCommandSender) }
                    Signal.handle(Signal("WINCH")) { lineReader?.redrawLine() }
                }
                term.handle(Terminal.Signal.INT) { onUserInterrupt(ConsoleCommandSender) }
                term.handle(Terminal.Signal.TSTP) { onUserInterrupt(ConsoleCommandSender) }
                term.handle(Terminal.Signal.WINCH) { lineReader?.redrawLine() }

                reader = LineReaderBuilder.builder()
                    .terminal(term)
                    .parser(LineParser)
                    .completer { _, line, candidates ->
                        line as ParsedLine
                        candidates?.addAll(runBlocking { ConsoleCommandSender.invokeTabComplete(line) })
                    }
                    .variable(LineReader.HISTORY_FILE, historyFile)
                    .build() as LineReaderImpl
                AutopairWidgets(reader, true).enable()
                AutosuggestionWidgets(reader).enable()
            }
        } catch (_: Throwable) {
            runCatching { term?.close() }
            term = null
            reader = null
        }
        this.terminal = term
        this.lineReader = reader
    }

    fun onUserInterrupt(sender: CommandSender) = runBlocking {
        sender.err("Received interrupt signal. Use \"stop\" command to shut down cleanly.")
    }

    private val historyFile: File
        get() = File(dataDir, "command_history.txt")

    private var success = true
    private fun parsePrompt(prompt: String): String =
        "${if (success) SimpleAnsiColor.CYAN.bright() else SimpleAnsiColor.RED.bright()}$prompt${RESET}"

    private val prompt: String get() = parsePrompt("Voirilean > ")
    private val rightPrompt: String get() = parsePrompt("<| VOIRILEAN |>")

    object ConsoleCommandSender : CommandSender("Console") {
        override suspend fun out(line: String) = println(parseLine(line, false))
        override suspend fun err(line: String) = println(parseLine(line, true))
        override suspend fun clear() = Console.clear()
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun startConsoleCommandHandler() = GlobalScope.launch(Dispatchers.IO) {
        val reader = lineReader ?: return@launch
        while (true) {
            val line: String = try {
                reader.readLine(prompt, rightPrompt, null as Char?, null)
                (reader.parsedLine as ParsedLine).rawLine
            } catch (_: UserInterruptException) {
                onUserInterrupt(ConsoleCommandSender)
                continue
            } catch (_: EndOfFileException) {
                logger.warning("Console input closed")
                break
            }
            success = ConsoleCommandSender.invokeCommand(line)
        }
    }

    fun println(o: Any) {
        if (lineReader != null && lineReader.isReading) {
            return lineReader.printAbove("\r$o")
        }
        terminal?.writer()?.println(o) ?: nativeOut.println(o)
    }

    fun clear() {
        nativeOut.print("\u001bc")
        if (lineReader != null && lineReader.isReading) {
            lineReader.redrawLine()
        }
    }
}
