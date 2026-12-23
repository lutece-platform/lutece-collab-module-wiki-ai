/*
 * Copyright (c) 2002-2026, City of Paris
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 *
 *  1. Redistributions of source code must retain the above copyright notice
 *     and the following disclaimer.
 *
 *  2. Redistributions in binary form must reproduce the above copyright notice
 *     and the following disclaimer in the documentation and/or other materials
 *     provided with the distribution.
 *
 *  3. Neither the name of 'Mairie de Paris' nor 'Lutece' nor the names of its
 *     contributors may be used to endorse or promote products derived from
 *     this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 *
 * License 1.0
 */
package fr.paris.lutece.plugins.wiki.modules.ai.service.rag;

import java.io.IOException;
import java.util.List;

import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.mapping.DenseVectorIndexOptionsType;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.elasticsearch.ElasticsearchConfigurationKnn;
import dev.langchain4j.store.embedding.elasticsearch.ElasticsearchEmbeddingStore;
import fr.paris.lutece.portal.service.init.ShutdownService;
import fr.paris.lutece.portal.service.util.AppLogService;
import fr.paris.lutece.portal.service.util.AppPropertiesService;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * Service for managing Elasticsearch connections and embedding stores for wiki AI. Implements ShutdownService for proper resource cleanup.
 */
@ApplicationScoped
public class ElasticsearchService implements ShutdownService
{
    private static final String PROPERTY_ES_HOST = "wiki.ai.elasticsearch.host";
    private static final String PROPERTY_ES_PORT = "wiki.ai.elasticsearch.port";
    private static final String PROPERTY_ES_PROTOCOL = "wiki.ai.elasticsearch.protocol";
    private static final String PROPERTY_ES_USERNAME = "wiki.ai.elasticsearch.username";
    private static final String PROPERTY_ES_PASSWORD = "wiki.ai.elasticsearch.password";
    private static final String PROPERTY_ELASTICSEARCH_INDEX_PREFIX = "wiki.ai.elasticsearch.index.prefix";

    private static final String DEFAULT_INDEX_PREFIX = "wiki_ai_";
    private static final int DEFAULT_ES_PORT = 9200;
    private static final String INDEX_SUFFIX = "embeddings";
    private static final String SERVER_URL_FORMAT = "%s://%s:%d";

    private static final String LOG_ELASTICSEARCH_URL = "Elasticsearch URL: {}";
    private static final String LOG_CREATED_INDEX = "Created Elasticsearch index: {}";
    private static final String LOG_CLIENT_REBUILT = "Elasticsearch client rebuilt after its I/O reactor died";
    private static final String LOG_CLIENT_CLOSED = "Elasticsearch clients closed successfully";
    private static final String LOG_ERROR_CLOSING = "Error closing Elasticsearch clients: {}";
    private static final String ERROR_CREATING_INDEX = "Error creating Elasticsearch index: {}";
    private static final String ERROR_FAILED_CREATE_INDEX = "Failed to create Elasticsearch index";
    private static final String ERROR_NOT_WRITABLE = "Elasticsearch does not accept writes: ";

    private static final int NUM_CANDIDATES = 100;
    private static final int HNSW_M = 16;
    private static final int HNSW_EF_CONSTRUCTION = 100;
    private static final DenseVectorIndexOptionsType HNSW_TYPE = DenseVectorIndexOptionsType.Hnsw;
    private static final String MAPPING_PROPERTY_TEXT = "text";
    private static final String MAPPING_PROPERTY_VECTOR = "vector";
    private static final List<String> WRITE_CHECK_IDS = List.of( "write_check" );

    private String _strProtocol;
    private String _strHost;
    private int _nPort;
    private String _strUsername;
    private String _strPassword;
    private volatile RestClient _restClient;
    private volatile RestClientTransport _transport;
    private volatile ElasticsearchClient _client;
    private String _indexName;
    private volatile boolean _bIndexReady;

    /**
     * Initializes the Elasticsearch clients after CDI construction, without talking to the server:
     * anything that can fail is deferred to the first operation.
     */
    @PostConstruct
    public void init( )
    {
        _strHost = AppPropertiesService.getProperty( PROPERTY_ES_HOST );
        _nPort = AppPropertiesService.getPropertyInt( PROPERTY_ES_PORT, DEFAULT_ES_PORT );
        _strProtocol = AppPropertiesService.getProperty( PROPERTY_ES_PROTOCOL );
        _strUsername = AppPropertiesService.getProperty( PROPERTY_ES_USERNAME );
        _strPassword = AppPropertiesService.getProperty( PROPERTY_ES_PASSWORD );
        _indexName = AppPropertiesService.getProperty( PROPERTY_ELASTICSEARCH_INDEX_PREFIX, DEFAULT_INDEX_PREFIX ) + INDEX_SUFFIX;

        buildClients( );
    }

    /**
     * Builds the rest client, the transport and the typed client bound to it.
     */
    private void buildClients( )
    {
        _restClient = createRestClient( _strProtocol, _strHost, _nPort, _strUsername, _strPassword );
        _transport = new RestClientTransport( _restClient, new JacksonJsonpMapper( ) );
        _client = new ElasticsearchClient( _transport );
    }

    /**
     * Creates and configures the RestClient instance with authentication if needed.
     *
     * @param protocol
     *            the protocol (http/https)
     * @param host
     *            the Elasticsearch host
     * @param port
     *            the Elasticsearch port
     * @param username
     *            the username (can be null)
     * @param password
     *            the password (can be null)
     * @return configured RestClient instance
     */
    private RestClient createRestClient( String protocol, String host, int port, String username, String password )
    {
        String serverUrl = String.format( SERVER_URL_FORMAT, protocol, host, port );
        AppLogService.info( LOG_ELASTICSEARCH_URL, serverUrl );

        RestClientBuilder builder = RestClient.builder( HttpHost.create( serverUrl ) );

        if ( username != null && !username.isEmpty( ) )
        {
            CredentialsProvider creds = new BasicCredentialsProvider( );
            creds.setCredentials( AuthScope.ANY, new UsernamePasswordCredentials( username, password ) );
            builder.setHttpClientConfigCallback( h -> h.setDefaultCredentialsProvider( creds ) );
        }

        return builder.build( );
    }

    /**
     * Creates an embedding store for wiki content.
     *
     * @return the configured embedding store
     */
    public EmbeddingStore<TextSegment> createEmbeddingStore( )
    {
        ensureUsable( );
        ElasticsearchConfigurationKnn configuration = ElasticsearchConfigurationKnn.builder( ).numCandidates( NUM_CANDIDATES ).build( );

        return new ElasticsearchEmbeddingStore( configuration, _restClient, _indexName );
    }

    /**
     * Checks that the index accepts writes, creating it when it is missing: deletes a document that does not exist, through the same bulk request as an
     * indexation. Throws on failure, including when a class of the client cannot be loaded.
     */
    public void checkWritable( )
    {
        try
        {
            ensureClientAlive( );
            createIndexIfNotExists( );
            createEmbeddingStore( ).removeAll( WRITE_CHECK_IDS );
        }
        catch( RuntimeException | LinkageError e )
        {
            throw new IllegalStateException( ERROR_NOT_WRITABLE + e.getMessage( ), e );
        }
    }

    /**
     * Gets the Elasticsearch client.
     *
     * @return the Elasticsearch client
     */
    public ElasticsearchClient getClient( )
    {
        ensureUsable( );
        return _client;
    }

    /**
     * Gets the index name.
     *
     * @return the index name
     */
    public String getIndexName( )
    {
        return _indexName;
    }

    /**
     * Puts the service in a usable state before an operation: a live client, and the index created
     * once. Failing here stays a per-operation failure the caller can retry on the next run.
     */
    private void ensureUsable( )
    {
        ensureClientAlive( );

        if ( _bIndexReady )
        {
            return;
        }

        synchronized( this )
        {
            if ( !_bIndexReady )
            {
                createIndexIfNotExists( );
            }
        }
    }

    /**
     * Rebuilds the clients when the underlying I/O reactor died: hammering an unreachable server can
     * kill it, and a dead reactor cancels every later request forever, even once the server is back.
     */
    private void ensureClientAlive( )
    {
        if ( _restClient.isRunning( ) )
        {
            return;
        }

        synchronized( this )
        {
            if ( !_restClient.isRunning( ) )
            {
                closeClients( );
                buildClients( );
                AppLogService.info( LOG_CLIENT_REBUILT );
            }
        }
    }

    /**
     * Closes the clients, ignoring failures: they are only closed when already dead.
     */
    private void closeClients( )
    {
        try
        {
            _transport.close( );
            _restClient.close( );
        }
        catch( IOException e )
        {
            AppLogService.debug( LOG_ERROR_CLOSING, e.getMessage( ) );
        }
    }

    /**
     * Creates the Elasticsearch index if it does not exist. Throws on failure.
     */
    public void createIndexIfNotExists( )
    {
        try
        {
            boolean indexExists = _client.indices( ).exists( c -> c.index( _indexName ) ).value( );

            if ( !indexExists )
            {
                _client.indices( ).create( c -> c.index( _indexName ).mappings( m -> m.properties( MAPPING_PROPERTY_TEXT, p -> p.text( t -> t ) ).properties(
                        MAPPING_PROPERTY_VECTOR,
                        p -> p.denseVector( dv -> dv.indexOptions( dvio -> dvio.m( HNSW_M ).efConstruction( HNSW_EF_CONSTRUCTION ).type( HNSW_TYPE ) ) ) ) ) );

                AppLogService.info( LOG_CREATED_INDEX, _indexName );
            }

            _bIndexReady = true;
        }
        catch( ElasticsearchException | IOException e )
        {
            AppLogService.error( ERROR_CREATING_INDEX, _indexName, e );
            throw new RuntimeException( ERROR_FAILED_CREATE_INDEX, e );
        }
    }

    @Override
    public String getName( )
    {
        return "ElasticsearchService";
    }

    @Override
    public void process( )
    {
        try
        {
            if ( _client != null )
            {
                _client.shutdown( );
            }
            if ( _transport != null )
            {
                _transport.close( );
            }
            if ( _restClient != null )
            {
                _restClient.close( );
            }
            AppLogService.info( LOG_CLIENT_CLOSED );
        }
        catch( IOException e )
        {
            AppLogService.error( LOG_ERROR_CLOSING, e.getMessage( ), e );
        }
    }
}
