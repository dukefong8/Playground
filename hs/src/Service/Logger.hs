{-# LANGUAGE BlockArguments    #-}
{-# LANGUAGE GHC2024           #-}
{-# LANGUAGE OverloadedStrings #-}

-- | The app logger: fast-logger behind colog actions, acquired by the scope
-- that owns the server and silenced when that scope closes.
module Service.Logger
  ( logDebug
  , logInfo
  , logError
  , nullLogger
  , loggerScope
  ) where

import Colog.Core.Action (LogAction (..), cmap)
import Colog.Message qualified as Colog
import Colog.Monad (LoggerT, usingLoggerT)
import Fx (Scope, acquire, registerRelease, runTotalIO)
import System.IO.Unsafe (unsafePerformIO)
import System.Log.FastLogger (FastLogger, LogStr, LogType' (LogStdout), defaultBufSize, newFastLogger, toLogStr)

-- | Where log lines go: the stdout fast-logger installed by 'loggerScope', or
-- nothing until one is installed and after it is released. One per process,
-- the same shape as 'Service.Grace.installed'.
installed :: IORef (LogStr -> IO ())
installed = unsafePerformIO (newIORef (const pass))
{-# NOINLINE installed #-}

-- | Acquire the stdout fast-logger for the lifetime of the scope. Release
-- silences the process before closing the handle, so no line can be sent to a
-- closed logger.
loggerScope :: Scope IO Void ()
loggerScope = do
  (_, close) <- acquire (runTotalIO (const openLogger))
  registerRelease (runTotalIO (const (nullLogger >> close)))

openLogger :: IO (FastLogger, IO ())
openLogger = do
  logger <- newFastLogger (LogStdout defaultBufSize)
  writeIORef installed (fst logger)
  pure logger

nullLogger :: IO ()
nullLogger = writeIORef installed (const pass)

loggerAction :: MonadIO m => FastLogger -> LogAction m LogStr
loggerAction logger' = LogAction $ \logStr -> liftIO $ logger' logStr

fmtLogStr :: Colog.Message -> LogStr
fmtLogStr = toLogStr . (<> "\n") . Colog.fmtMessage

runLogger :: MonadIO m => LoggerT Colog.Message m a -> m a
runLogger action = do
  sink <- liftIO (readIORef installed)
  usingLoggerT (cmap fmtLogStr (loggerAction sink)) action

logDebug :: (HasCallStack, MonadIO m) => Text -> m ()
logDebug msg = withFrozenCallStack $ runLogger $ Colog.logDebug msg

logInfo :: (HasCallStack, MonadIO m) => Text -> m ()
logInfo msg =  withFrozenCallStack $ runLogger $ Colog.logInfo msg

logError :: (HasCallStack, MonadIO m) => Text -> m ()
logError msg = withFrozenCallStack $ runLogger $ Colog.logError msg
