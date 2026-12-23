package moe.antimony.hoshi.features.english.sasayaki.transcription

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal abstract class EnglishTranscriptionModule {
    @Binds
    @Singleton
    abstract fun repository(
        implementation: AndroidEnglishTranscriptionRepository,
    ): EnglishTranscriptionRepository

    @Binds
    @Singleton
    abstract fun backend(
        implementation: EnglishZipformerTranscriptionBackend,
    ): EnglishTranscriptionBackend
}
