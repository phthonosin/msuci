package com.musicplayer.app.di

import android.util.Log
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonDeserializationContext
import com.google.gson.JsonDeserializer
import com.google.gson.JsonElement
import com.musicplayer.app.BuildConfig
import com.musicplayer.app.data.remote.api.GeniusApi
import com.musicplayer.app.data.remote.api.LrcLibApi
import com.musicplayer.app.data.remote.api.LastFmApi
import com.musicplayer.app.data.remote.api.YoutubeApi
import com.musicplayer.app.data.remote.api.YouTubeMusicApiService
import com.musicplayer.app.data.remote.api.YouTubeText
import com.musicplayer.app.data.remote.api.YouTubeTextRun
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.lang.reflect.Type
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient {
        val logging = HttpLoggingInterceptor { message ->
            if (BuildConfig.DEBUG && (message.contains("Response") || message.contains("Content-Type") || message.contains("http"))) {
                Log.d("OkHttp", message)
            }
        }
        logging.level = HttpLoggingInterceptor.Level.HEADERS

        val userAgentInterceptor = Interceptor { chain ->
            val original = chain.request()
            val request = original.newBuilder()
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                .header("Accept", "application/json, text/html, */*")
                .build()
            chain.proceed(request)
        }
        
        return OkHttpClient.Builder()
            .addInterceptor(userAgentInterceptor)
            .apply { if (BuildConfig.DEBUG) addInterceptor(logging) }
            .followRedirects(true)
            .followSslRedirects(true)
            .connectionPool(ConnectionPool(30, 3, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Provides
    @Singleton
    fun provideLastFmApi(okHttpClient: OkHttpClient): LastFmApi {
        return Retrofit.Builder()
            .baseUrl("https://ws.audioscrobbler.com/2.0/")
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(LastFmApi::class.java)
    }

    @Provides
    @Singleton
    fun provideLrcLibApi(okHttpClient: OkHttpClient): LrcLibApi {
        return Retrofit.Builder()
            .baseUrl("https://lrclib.net/api/")
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(LrcLibApi::class.java)
    }

    @Provides
    @Singleton
    fun provideGeniusApi(okHttpClient: OkHttpClient): GeniusApi {
        return Retrofit.Builder()
            .baseUrl("https://api.genius.com/")
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(GeniusApi::class.java)
    }

    @Provides
    @Singleton
    fun provideYoutubeApi(okHttpClient: OkHttpClient): YoutubeApi {
        return Retrofit.Builder()
            .baseUrl("https://www.googleapis.com/youtube/v3/")
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(YoutubeApi::class.java)
    }

    @Provides
    @Singleton
    fun provideYouTubeMusicApiService(okHttpClient: OkHttpClient): YouTubeMusicApiService {
        return Retrofit.Builder()
            .baseUrl("https://music.youtube.com/")
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create(innerTubeGson))
            .build()
            .create(YouTubeMusicApiService::class.java)
    }

    /**
     * InnerTube is inconsistent about text shape: `title` can be `"Up next"` (a bare string)
     * in `next` responses but `{"runs": [...]}` elsewhere. Without this adapter Gson throws
     * and the whole response is discarded, which silently empties the radio/queue payloads.
     */
    private val innerTubeGson: Gson by lazy {
        GsonBuilder()
            .registerTypeAdapter(YouTubeText::class.java, object : JsonDeserializer<YouTubeText> {
                override fun deserialize(
                    json: JsonElement?,
                    typeOfT: Type?,
                    context: JsonDeserializationContext
                ): YouTubeText {
                    if (json == null || json.isJsonNull) return YouTubeText()
                    if (json.isJsonPrimitive) return YouTubeText(listOf(YouTubeTextRun(text = json.asString)))

                    val runsArray = if (json.isJsonArray) {
                        json.asJsonArray
                    } else {
                        json.asJsonObject.get("runs")?.takeIf { it.isJsonArray }?.asJsonArray
                    }
                    if (runsArray != null) {
                        val runs = runsArray.mapNotNull { element ->
                            runCatching {
                                context.deserialize<YouTubeTextRun>(element, YouTubeTextRun::class.java)
                            }.getOrNull()
                        }
                        return YouTubeText(runs)
                    }

                    val simple = json.asJsonObject.get("simpleText")?.takeIf { it.isJsonPrimitive }?.asString
                    return YouTubeText(simple?.let { listOf(YouTubeTextRun(text = it)) })
                }
            })
            .create()
    }
}
