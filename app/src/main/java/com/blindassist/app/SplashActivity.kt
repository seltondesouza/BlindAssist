package com.blindassist.app

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.view.animation.AnimationUtils
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity

class SplashActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        setContentView(R.layout.activity_splash)

        val centerBlock = findViewById<LinearLayout>(R.id.centerBlock)
        val teamBlock   = findViewById<LinearLayout>(R.id.teamBlock)

        val fadeIn    = AnimationUtils.loadAnimation(this, R.anim.fade_in)
        val slideUp   = AnimationUtils.loadAnimation(this, R.anim.slide_up_fade)

        // Logo + title fade in
        Handler(Looper.getMainLooper()).postDelayed({
            centerBlock.visibility = View.VISIBLE
            centerBlock.alpha = 1f
            centerBlock.startAnimation(fadeIn)
        }, 200)

        // Team credits slide up
        Handler(Looper.getMainLooper()).postDelayed({
            teamBlock.visibility = View.VISIBLE
            teamBlock.alpha = 1f
            teamBlock.startAnimation(slideUp)
        }, 900)

        // Navigate to main
        Handler(Looper.getMainLooper()).postDelayed({
            val fadeOut = AnimationUtils.loadAnimation(this, R.anim.fade_out)
            window.decorView.startAnimation(fadeOut)
            Handler(Looper.getMainLooper()).postDelayed({
                startActivity(Intent(this, MainActivity::class.java))
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
                finish()
            }, 600)
        }, 3200)
    }
}
