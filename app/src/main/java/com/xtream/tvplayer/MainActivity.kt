private fun initPlayer() {
     releasePlayer()
     val httpFactory = DefaultHttpDataSource.Factory()
         .setAllowCrossProtocolRedirects(true)
         .setConnectTimeoutMs(15000)
         .setReadTimeoutMs(20000)
         .setUserAgent("IPTVSmartersPlayer")

     val renderersFactory = DefaultRenderersFactory(this)
         .setEnableDecoderFallback(true)
         .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)

     val audioAttributes = AudioAttributes.Builder()
         .setUsage(C.USAGE_MEDIA)
         .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
         .build()

     exoPlayer = ExoPlayer.Builder(this, renderersFactory)
         .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
         .setAudioAttributes(audioAttributes, true)
         .build()

     playerView?.player = exoPlayer
 }
