package com.wantox86.kangfilex.di

import android.content.Context
import com.wantox86.kangfilex.data.DefaultVfsProviderFactory
import com.wantox86.kangfilex.data.db.AppDatabase
import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.data.repository.ServerRepository
import com.wantox86.kangfilex.data.security.AeadCredentialVault
import com.wantox86.kangfilex.data.security.CredentialVault
import com.wantox86.kangfilex.data.security.LazyCredentialVault
import com.wantox86.kangfilex.data.security.SharedPrefsSecretBlobStore
import com.wantox86.kangfilex.data.security.TinkAeadProvider
import com.wantox86.kangfilex.domain.vfs.VfsProviderFactory
import com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry

class AppContainer(context: Context) {

    private val appContext: Context = context.applicationContext

    val database: AppDatabase by lazy { AppDatabase.create(appContext) }

    val credentialVault: CredentialVault by lazy {
        LazyCredentialVault {
            AeadCredentialVault(
                aead = TinkAeadProvider.create(appContext),
                store = SharedPrefsSecretBlobStore(appContext)
            )
        }
    }

    val serverRepository: ServerRepository by lazy {
        ServerRepository(database.serverDao(), credentialVault)
    }

    val providerRegistry: VfsProviderRegistry = VfsProviderRegistry(LocalVfsProvider())

    var providerFactory: VfsProviderFactory = DefaultVfsProviderFactory()

    companion object {
        @Volatile
        var instance: AppContainer? = null

        fun requireInstance(): AppContainer =
            instance ?: error("AppContainer belum diinisialisasi")
    }
}
