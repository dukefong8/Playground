{-# LANGUAGE BlockArguments #-}
{-# LANGUAGE GHC2024        #-}
module Main
  ( main
  ) where

import Network.Wai.Handler.Warp qualified as Wai
import Rapid

import Fx (runFx, runTotalIO, scoping)
import Service.Hasql (poolScope)
import Service.Logger (loggerScope)
import Site (app)

-- $> main
main :: IO ()
main =
  rapid 0 \r ->
    restart r "server" serve

serve :: IO ()
serve =
  runFx $
    scoping (poolScope <* loggerScope) $
      runTotalIO \pool ->
        Wai.run 8000 (app pool)
