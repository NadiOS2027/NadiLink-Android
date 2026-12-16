package org.nadios.link

import android.app.Application
import org.nadios.link.core.LinkRepository

class LinkApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        LinkRepository.getInstance(this).refreshEnvironmentAsync()
    }
}
