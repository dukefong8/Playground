{-# LANGUAGE BlockArguments    #-}
{-# LANGUAGE OverloadedStrings #-}

-- | The Hasql service: the connection pool the app threads through its
-- handlers, its scoped lifetime, the session runner over it, and the hasql
-- session, statement and error types re-exported so call sites need only this
-- module.
module Service.Hasql
  ( Pool.Pool
  , module Hasql.Session
  , module Hasql.Statement
  , module Hasql.Errors
  , poolScope
  , acquirePool
  , releasePool
  , runDb
  ) where

import Fx (Scope, acquire, registerRelease, runTotalIO)
import Hasql.Connection.Settings qualified as Connection
import Hasql.Errors
import Hasql.Pool qualified as Pool
import Hasql.Pool.Config qualified as Pool
import Hasql.Session
import Hasql.Statement
import Pqi.Native qualified as Pqi

acquirePool :: IO Pool.Pool
acquirePool = do
  setting <- getConnectionSetting
  Pool.acquire
    Pqi.adapter
    ( Pool.settings
        [ Pool.size 8
        , Pool.acquisitionTimeout 10
        , Pool.agingTimeout 1800
        , Pool.idlenessTimeout 1800
        , Pool.staticConnectionSettings setting
        ]
    )

releasePool :: Pool.Pool -> IO ()
releasePool = Pool.release

-- | The pool for the lifetime of the scope, released on scope exit, thread
-- cancellation included. Acquisition and release are total IO: a failure is a
-- fatal application error, not an error a request could answer.
poolScope :: Scope IO Void Pool.Pool
poolScope = do
  pool <- acquire (runTotalIO (const acquirePool))
  registerRelease (runTotalIO (const (releasePool pool)))
  pure pool

runDb :: Pool.Pool -> Session a -> IO (Either Pool.UsageError a)
runDb = Pool.use

getConnectionSetting :: IO Connection.Settings
getConnectionSetting = do
  host     <- lookupEnv "PGHOST"
  port     <- lookupEnv "PGPORT"
  dbname   <- lookupEnv "PGDATABASE"
  user     <- lookupEnv "PGUSER"
  password <- lookupEnv "PGPASSWORD"
  return $ mconcat
    [ Connection.hostAndPort (maybe "127.0.0.1" toText host) (fromMaybe 5432 (readMaybe (fromMaybe "" port)))
    , Connection.dbname    (maybe "postgres"  toText dbname)
    , Connection.user      (maybe "postgres"  toText user)
    , Connection.password  (maybe (error "PGPASSWORD not set") toText password)
    ]
