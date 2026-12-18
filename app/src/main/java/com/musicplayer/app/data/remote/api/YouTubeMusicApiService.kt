package com.musicplayer.app.data.remote.api

import com.google.gson.annotations.SerializedName
import retrofit2.http.Body
import retrofit2.http.POST
import retrofit2.http.Query
import retrofit2.http.Headers

interface YouTubeMusicApiService {

    @Headers(
        "Content-Type: application/json",
        "Referer: https://music.youtube.com/",
        "Origin: https://music.youtube.com",
        "User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "X-YouTube-Client-Name: 67",
        "X-YouTube-Client-Version: 1.20250101.00.00"
    )
    @POST("youtubei/v1/search")
    suspend fun searchSongs(
        @Body body: YouTubeSearchRequestBody,
        @Query("key") apiKey: String? = DEFAULT_INNERTUBE_KEY
    ): YouTubeSearchResponse

    @Headers(
        "Content-Type: application/json",
        "Referer: https://music.youtube.com/",
        "Origin: https://music.youtube.com",
        "User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "X-YouTube-Client-Name: 67",
        "X-YouTube-Client-Version: 1.20250101.00.00"
    )
    @POST("youtubei/v1/browse")
    suspend fun getBrowse(
        @Body body: YouTubeBrowseRequestBody,
        @Query("key") apiKey: String? = DEFAULT_INNERTUBE_KEY
    ): YouTubeBrowseResponse

    @Headers(
        "Content-Type: application/json",
        "Referer: https://music.youtube.com/",
        "Origin: https://music.youtube.com",
        "User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "X-YouTube-Client-Name: 67",
        "X-YouTube-Client-Version: 1.20250101.00.00"
    )
    @POST("youtubei/v1/next")
    suspend fun getNext(
        @Body body: YouTubeNextRequestBody,
        @Query("key") apiKey: String? = DEFAULT_INNERTUBE_KEY
    ): YouTubeNextResponse

    companion object {
        /**
         * Public WEB_REMIX InnerTube key. InnerTube still accepts keyless requests, but
         * supplying the key keeps responses consistent across regions.
         */
        const val DEFAULT_INNERTUBE_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    }
}

data class YouTubeBrowseRequestBody(
    val context: YouTubeContext = YouTubeContext(),
    val browseId: String
)

data class YouTubeNextRequestBody(
    val context: YouTubeContext = YouTubeContext(),
    val videoId: String? = null,
    val playlistId: String? = null,
    val index: Int? = null,
    val params: String? = null
)

data class YouTubeBrowseResponse(
    val contents: YouTubeBrowseContents? = null,
    val header: YouTubeBrowseHeader? = null
)

data class YouTubeBrowseHeader(
    @SerializedName("musicVisualHeaderRenderer")
    val musicVisualHeaderRenderer: YouTubeVisualHeaderRenderer? = null
)

data class YouTubeVisualHeaderRenderer(
    val title: YouTubeText? = null
)

data class YouTubeBrowseContents(
    @SerializedName("singleColumnBrowseResultsRenderer")
    val singleColumnBrowseResults: YouTubeSingleColumnBrowseResults? = null,
    @SerializedName("sectionListRenderer")
    val sectionListRenderer: YouTubeSectionListRenderer? = null,
    @SerializedName("tabbedSearchResultsRenderer")
    val tabbedSearchResults: YouTubeTabbedSearchResults? = null
)

data class YouTubeSingleColumnBrowseResults(
    val tabs: List<YouTubeTab>? = null
)

data class YouTubeSectionListRenderer(
    val contents: List<YouTubeSection>? = null
)

data class YouTubeNextResponse(
    val contents: YouTubeNextContents? = null
)

data class YouTubeNextContents(
    @SerializedName("singleColumnMusicWatchNextResultsRenderer")
    val singleColumnMusicWatchNextResults: YouTubeWatchNextResults? = null
)

data class YouTubeWatchNextResults(
    val results: YouTubeWatchNextResultsContainer? = null,
    val tabbedRenderer: YouTubeTabbedRenderer? = null
)

data class YouTubeWatchNextResultsContainer(
    val results: YouTubeWatchNextResultsInnerContainer? = null
)

data class YouTubeWatchNextResultsInnerContainer(
    val contents: List<YouTubeNextContentItem>? = null
)

data class YouTubeNextContentItem(
    @SerializedName("musicResponsiveListItemRenderer")
    val musicResponsiveListItemRenderer: YouTubeMusicRenderer? = null
)

data class YouTubeTabbedRenderer(
    @SerializedName("watchNextTabbedResultsRenderer")
    val watchNextTabbedResults: YouTubeWatchNextTabbedResults? = null
)

data class YouTubeWatchNextTabbedResults(
    val tabs: List<YouTubeNextTab>? = null
)

data class YouTubeNextTab(
    val tabRenderer: YouTubeNextTabRenderer? = null
)

data class YouTubeNextTabRenderer(
    val title: YouTubeText? = null,
    val endpoint: YouTubeNavigationEndpoint? = null,
    val content: YouTubeNextTabContent? = null
)

data class YouTubeNextTabContent(
    @SerializedName("musicQueueRenderer")
    val musicQueueRenderer: YouTubeMusicQueueRenderer? = null,
    @SerializedName("sectionListRenderer")
    val sectionList: YouTubeSectionListRenderer? = null
)

data class YouTubeMusicQueueRenderer(
    val content: YouTubeMusicQueueContent? = null
)

data class YouTubeMusicQueueContent(
    @SerializedName("playlistPanelRenderer")
    val playlistPanelRenderer: YouTubePlaylistPanelRenderer? = null
)

data class YouTubePlaylistPanelRenderer(
    val contents: List<YouTubePlaylistPanelItem>? = null
)

data class YouTubePlaylistPanelItem(
    @SerializedName("playlistPanelVideoRenderer")
    val playlistPanelVideoRenderer: YouTubePlaylistPanelVideoRenderer? = null
)

data class YouTubePlaylistPanelVideoRenderer(
    val videoId: String? = null,
    val title: YouTubeText? = null,
    val longBylineText: YouTubeText? = null,
    val lengthText: YouTubeText? = null,
    @SerializedName("thumbnail")
    val thumbnail: YouTubeThumbnailContainer? = null
)

data class YouTubeSearchRequestBody(
    val context: YouTubeContext = YouTubeContext(),
    val query: String,
    val params: String? = null
)

data class YouTubeContext(
    val client: YouTubeClient = YouTubeClient(),
    val user: YouTubeUser = YouTubeUser()
) {
    data class YouTubeClient(
        val clientName: String = "WEB_REMIX",
        val clientVersion: String = "1.20250101.00.00",
        val hl: String = "en",
        val gl: String = "US"
    )
    data class YouTubeUser(
        val lockedSafetyMode: Boolean = false
    )
}

data class YouTubeSearchResponse(
    val contents: YouTubeContents? = null
)

data class YouTubeContents(
    @SerializedName("tabbedSearchResultsRenderer")
    val tabbedSearchResults: YouTubeTabbedSearchResults? = null
)

data class YouTubeTabbedSearchResults(
    val tabs: List<YouTubeTab>? = null
)

data class YouTubeTab(
    val tabRenderer: YouTubeTabRenderer? = null
)

data class YouTubeTabRenderer(
    val content: YouTubeTabContent? = null
)

data class YouTubeTabContent(
    @SerializedName("sectionListRenderer")
    val sectionList: YouTubeSectionList? = null
)

data class YouTubeSectionList(
    val contents: List<YouTubeSection>? = null
)

data class YouTubeSection(
    @SerializedName("musicShelfRenderer")
    val musicShelf: YouTubeMusicShelf? = null,
    @SerializedName("musicDescriptionShelfRenderer")
    val musicDescriptionShelf: YouTubeMusicDescriptionShelf? = null,
    @SerializedName("itemSectionRenderer")
    val itemSectionRenderer: YouTubeItemSectionRenderer? = null
)

data class YouTubeItemSectionRenderer(
    val contents: List<YouTubeMusicShelfItem>? = null
)

data class YouTubeMusicDescriptionShelf(
    val description: YouTubeText? = null
)

data class YouTubeMusicShelf(
    val contents: List<YouTubeMusicShelfItem>? = null
)

data class YouTubeMusicShelfItem(
    @SerializedName("musicResponsiveListItemRenderer")
    val musicResponsiveListItemRenderer: YouTubeMusicRenderer? = null
)

data class YouTubeMusicRenderer(
    val flexColumns: List<YouTubeFlexColumn>? = null,
    val playlistItemData: YouTubePlaylistItemData? = null,
    val navigationEndpoint: YouTubeNavigationEndpoint? = null,
    val thumbnail: YouTubeThumbnailContainer? = null
)

data class YouTubeFlexColumn(
    @SerializedName("musicResponsiveListItemFlexColumnRenderer")
    val musicResponsiveListItemFlexColumnRenderer: YouTubeFlexColumnRenderer? = null
)

data class YouTubeFlexColumnRenderer(
    val text: YouTubeText? = null
)

data class YouTubeText(
    val runs: List<YouTubeTextRun>? = null
)

data class YouTubeTextRun(
    val text: String? = null,
    val navigationEndpoint: YouTubeNavigationEndpoint? = null
)

data class YouTubeNavigationEndpoint(
    val browseEndpoint: YouTubeBrowseEndpoint? = null,
    val watchEndpoint: YouTubeWatchEndpoint? = null
)

data class YouTubeWatchEndpoint(
    val videoId: String? = null
)

data class YouTubeBrowseEndpoint(
    val browseId: String? = null,
    val browseEndpointContextSupportedConfigs: YouTubeBrowseContext? = null
)

data class YouTubeBrowseContext(
    val browseEndpointContextMusicConfig: YouTubeMusicConfig? = null
)

data class YouTubeMusicConfig(
    val pageType: String? = null
)

data class YouTubePlaylistItemData(
    val videoId: String? = null
)

data class YouTubeThumbnailContainer(
    @SerializedName("musicThumbnailRenderer")
    val musicThumbnailRenderer: YouTubeThumbnailRenderer? = null
)

data class YouTubeThumbnailRenderer(
    val thumbnail: YouTubeThumbnails? = null
)

data class YouTubeThumbnails(
    val thumbnails: List<YouTubeThumbnail>? = null
)

data class YouTubeThumbnail(
    val url: String,
    val width: Int? = null,
    val height: Int? = null
)
