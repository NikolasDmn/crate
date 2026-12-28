package crate.app

import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.map.Mapper
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade

class CrateApp : Application(), SingletonImageLoader.Factory {
    val graph by lazy { Graph(this) }

    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .components {
            add(Mapper<Cover, String> { cover, _ -> graph.coverAddress(cover.id) })
            add(OkHttpNetworkFetcherFactory(callFactory = { graph.http }))
        }
        .crossfade(true)
        .build()
}

/** A cover on the signed-in server, or its copy on this phone. */
data class Cover(val id: String)

val Context.graph: Graph get() = (applicationContext as CrateApp).graph
