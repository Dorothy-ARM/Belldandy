package moe.antimony.hoshi.features.english.statistics

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal abstract class EnglishStatisticsModule {
    @Binds
    @Singleton
    abstract fun bindRepository(repository: AndroidStatisticsRepository): StatisticsRepository

    @Binds
    abstract fun bindDateProvider(provider: SystemStatisticsDateProvider): StatisticsDateProvider

    companion object {
        @Provides
        @JvmStatic
        @Singleton
        fun provideSettings(@ApplicationContext context: Context): StatisticsSettingsRepository =
            context.statisticsSettingsRepository()
    }
}
