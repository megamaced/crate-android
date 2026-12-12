package com.megamaced.crate.di

import com.megamaced.crate.data.api.FilesAppClient
import com.megamaced.crate.data.api.SsoFilesAppClient
import com.megamaced.crate.data.auth.LoginSession
import com.megamaced.crate.data.auth.SessionManager
import com.megamaced.crate.data.auth.SessionSignals
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class AuthModule {
    @Binds
    @Singleton
    abstract fun bindSessionSignals(impl: SessionManager): SessionSignals

    @Binds
    @Singleton
    abstract fun bindLoginSession(impl: SessionManager): LoginSession

    @Binds
    @Singleton
    abstract fun bindFilesAppClient(impl: SsoFilesAppClient): FilesAppClient
}
