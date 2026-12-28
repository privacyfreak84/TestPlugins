// The app only offers an update when this number goes up.
version = 10

cloudstream {
    authors     = listOf("Dorara")
    language    = "hi"
    description = "Doraemon movies, seasons, specials and short movies from Dora Bash"
    status  = 1
    tvTypes = listOf("Anime", "AnimeMovie", "Cartoon")
    iconUrl = "https://dorabash.in/wp-content/uploads/2025/11/20210525_121800-6.png"
}

dependencies {
    // Dispatchers.Main, used to drive the Cloudflare WebView.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
