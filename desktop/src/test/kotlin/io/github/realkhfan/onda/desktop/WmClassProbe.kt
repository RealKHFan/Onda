package io.github.realkhfan.onda.desktop

/**
 * Started as its own program by [PcPagesTest]: starts Onda's watchdog as Main.kt does, then prints the name Java gave the app's
 * windows (the class the taskbar groups by). It must be this program's main class, not the watchdog thread's.
 */
object WmClassProbe {
    @JvmStatic fun main(args: Array<String>) {
        Report.file = java.io.File(args[0])
        Report.start()
        Thread.sleep(1500) // the watchdog has asked the window system for an answer by now
        val f = Class.forName("sun.awt.X11.XToolkit").getDeclaredField("awtAppClassName")
        f.isAccessible = true
        println("CLASS=" + f.get(null))
        System.out.flush()
        Runtime.getRuntime().halt(0) // the watchdog keeps the window system's threads going
    }
}
