package com.nxlink.app.clipboard

import android.os.IBinder
import java.util.Base64

object ClipboardProbe {

    @JvmStatic
    fun main(args: Array<String>) {
        val binder = runCatching {
            Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "clipboard") as? IBinder
        }.getOrNull() ?: return

        val service = runCatching {
            Class.forName("android.content.IClipboard\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        }.getOrNull() ?: return

        val methods = service.javaClass.methods.toList()
            .ifEmpty { Class.forName("android.content.IClipboard").declaredMethods.toList() }
        val method = methods.firstOrNull { it.name == "getPrimaryClip" } ?: run {
            System.out.println("ERR no-method")
            System.out.flush()
            return
        }

        val args = method.parameterTypes.mapIndexed { index, type ->
            when {
                type == String::class.java -> if (index == 0) "com.nxlink.app" else null
                type == Int::class.javaPrimitiveType -> 0
                type == Boolean::class.javaPrimitiveType -> false
                else -> null
            }
        }.toTypedArray()

        var last = ""
        while (true) {
            try {
                val clip = method.invoke(service, *args) as? android.content.ClipData
                val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                if (text != null && text != last) {
                    last = text
                    System.out.println(Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8)))
                    System.out.flush()
                }
            } catch (t: Throwable) {
                System.out.println("ERR " + (t.message ?: t.javaClass.simpleName))
                System.out.flush()
            }
            Thread.sleep(300)
        }
    }
}
