{-# LANGUAGE BlockArguments #-}
{-# LANGUAGE GHC2024        #-}
module Main
  ( main
  ) where

import Network.Wai.Handler.Warp qualified as Wai
import Rapid

import Service.Hasql (withPool)
import Service.Logger (withLogger)
import Site (app)

main :: IO ()
main =
  rapid 0 \r ->
    restart r "server" serve

serve :: IO ()
serve =
  withPool \pool ->
    withLogger do
      Wai.run 8000 (app pool)
