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
  , withLogger
  ) where

import Colog.Core.Action (LogAction (..), cmap)
import Colog.Message qualified as Colog
import Colog.Monad (LoggerT, usingLoggerT)
import Control.Exception (bracket)
import System.IO.Unsafe (unsafePerformIO)
import System.Log.FastLogger (FastLogger, LogStr, LogType' (LogStdout), defaultBufSize, newFastLogger, toLogStr)

-- | Where log lines go: the stdout fast-logger installed by 'withLogger', or
-- nothing until one is installed and after it is released. One per process.
installed :: IORef (LogStr -> IO ())
installed = unsafePerformIO (newIORef (const pass))
{-# NOINLINE installed #-}

-- | Install the stdout fast-logger for the duration of the action. Release
-- silences the process before closing the handle, so no line can be sent to a
-- closed logger.
withLogger :: IO a -> IO a
withLogger action =
  bracket openLogger (\(_, close) -> nullLogger >> close) (const action)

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
