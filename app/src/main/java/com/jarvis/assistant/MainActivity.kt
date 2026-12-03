package com.jarvis.assistant

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val welcome = TextView(this).apply {
            text = "JARVIS\n\nBase Android créée. Le cerveau IA sera ajouté après validation du socle."
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }

        setContentView(welcome)
    }
}
